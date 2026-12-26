"""YTMusic-MP3 - Descarga playlists de YouTube / YouTube Music como MP3.

Uso personal y local. Escuchas este material bajo tu responsabilidad:
respeta los Términos de Servicio de YouTube y los derechos de autor.

Solo escucha en 127.0.0.1; no expongas esta app a Internet.
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unicodedata
import urllib.request
import uuid
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from flask import Flask, jsonify, request, send_from_directory

try:
    import imageio_ffmpeg
    FFMPEG_PATH = imageio_ffmpeg.get_ffmpeg_exe()
except Exception:  # pragma: no cover
    FFMPEG_PATH = shutil.which("ffmpeg") or "ffmpeg"


def find_deno() -> str | None:
    """yt-dlp necesita un runtime JS para algunos formatos de YouTube."""
    found = shutil.which("deno")
    if found:
        return found
    local = os.environ.get("LOCALAPPDATA")
    if local:
        candidate = Path(local) / "Microsoft" / "WinGet" / "Packages" / \
            "DenoLand.Deno_Microsoft.Winget.Source_8wekyb3d8bbwe" / "deno.exe"
        if candidate.is_file():
            return str(candidate)
    return None


DENO_PATH = find_deno()
JS_RUNTIME_ARGS = ["--js-runtimes", f"deno:{DENO_PATH}"] if DENO_PATH else []
BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
DEFAULT_DOWNLOAD_DIR = Path.home() / "Music" / "YouTube Music MP3"

# Versión de la app: 1.0 = base · 1.1 = criterio «ya la tienes» · 1.2 = rango 1–7 min
# 1.3 = actualización automática al iniciar · 1.4 = recorte por canción antes de descargar
# 1.5 = aviso claro para canales Topic / canales sin lista descargable
# 1.6 = canal Topic sin lista: buscar todas las canciones del artista y listarlas
# 1.7 = sin tope de 20: la lista sale de la discografía oficial del artista
#       (Innertube de YouTube Music); el buscador de la 1.6 queda de respaldo
APP_VERSION = "2.0"

# Auto-actualización: al arrancar se mira la versión publicada en GitHub
# (rama main de este mismo repo) y, si es mayor, se descargan los archivos
# de la app y el proceso se reinicia con el código nuevo. Sin red o con
# cualquier fallo, la app sigue con su versión actual. Desactivable con
# YTMP3_NO_UPDATE=1; YTMP3_UPDATED es el guarda interno anti-bucle.
UPDATE_BASE = os.environ.get(
    "YTMP3_UPDATE_BASE", "https://raw.githubusercontent.com/SandovalJon/ytmp3/main")
UPDATE_FILES = ["app.py", "static/index.html", "static/app.js", "static/style.css", "Iniciar.cmd"]


def _fetch_text(url: str, timeout: float) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "ytmp3-updater"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode("utf-8")


def _version_tuple(v) -> tuple:
    try:
        return tuple(int(x) for x in str(v).strip().split("."))
    except ValueError:
        return (0,)


def maybe_self_update() -> bool:
    """True si se aplicó una actualización (el llamador debe reiniciar)."""
    if os.environ.get("YTMP3_NO_UPDATE") or os.environ.get("YTMP3_UPDATED"):
        return False
    try:
        remote_src = _fetch_text(f"{UPDATE_BASE}/app.py", timeout=4)
        m = re.search(r'APP_VERSION\s*=\s*"([^"]+)"', remote_src)
        if not m:
            return False
        remote_ver = m.group(1)
        if _version_tuple(remote_ver) <= _version_tuple(APP_VERSION):
            return False
        print(f"Actualización disponible: v{APP_VERSION} -> v{remote_ver}. Descargando...")
        staged = {}
        for rel in UPDATE_FILES:
            staged[rel] = remote_src if rel == "app.py" else _fetch_text(f"{UPDATE_BASE}/{rel}", timeout=10)
            if not staged[rel].strip():
                raise ValueError(f"archivo vacío: {rel}")
        compile(staged["app.py"], "app.py", "exec")  # el nuevo app.py debe ser válido
        for rel, content in staged.items():
            dest = BASE_DIR / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            tmp = dest.with_suffix(dest.suffix + ".new")
            tmp.write_text(content, encoding="utf-8", newline="")
            os.replace(tmp, dest)
        print(f"Actualizado a v{remote_ver}.")
        return True
    except Exception as exc:
        print(f"Aviso: no se pudo completar la actualización ({exc}). Se sigue con v{APP_VERSION}.")
        return False

VALID_URL_RE = re.compile(r"^(https?://)?(www\.|m\.|music\.)?youtube(-nocookie)?\.com/", re.I)
YOUTUBE_HOST_HINTS = ("youtube.com", "youtu.be", "music.youtube.com")

app = Flask(__name__, static_folder=str(STATIC_DIR), static_url_path="")

JOBS = {}
JOBS_LOCK = threading.Lock()

# Descargas simultáneas por trabajo (1-4). Ajustable con YTMP3_PARALLEL=2.
try:
    MAX_PARALLEL = max(1, min(4, int(os.environ.get("YTMP3_PARALLEL", "3"))))
except (TypeError, ValueError):
    MAX_PARALLEL = 3
# Historial: se purgan trabajos terminados de más de 1 día y se topa en 30.
JOB_TTL_SECS = 24 * 3600
MAX_JOBS = 30


def kill_proc_tree(proc) -> None:
    """Termina un yt-dlp y su ffmpeg hijo (evita huérfanos al cancelar)."""
    try:
        if proc is None or proc.poll() is not None:
            return
        if sys.platform.startswith("win"):
            try:
                subprocess.run(
                    ["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=10,
                )
                return
            except Exception:
                pass
        try:
            proc.terminate()
        except Exception:
            pass
        try:
            proc.wait(timeout=5)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
    except Exception:
        pass


def purge_jobs() -> None:
    now = time.time()
    with JOBS_LOCK:
        for jid in [k for k, j in JOBS.items()
                    if j.get("status") != "descargando"
                    and j.get("finished") and now - j["finished"] > JOB_TTL_SECS]:
            JOBS.pop(jid, None)
        if len(JOBS) > MAX_JOBS:
            ordered = sorted(JOBS.values(), key=lambda j: j.get("created", 0))
            excess = len(JOBS) - MAX_JOBS
            dropped = 0
            for j in ordered:
                if dropped >= excess:
                    break
                if j.get("status") != "descargando" and JOBS.pop(j["id"], None) is not None:
                    dropped += 1


def sanitize_filename(name: str, fallback: str = "Playlist", max_len: int = 80) -> str:
    name = (name or "").strip()
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", name)
    name = re.sub(r"\s+", " ", name).strip(" .")
    if not name:
        name = fallback
    return name[:max_len].rstrip(" .") or fallback


def title_key(title: str) -> str:
    """Clave comparable de un título: sin acentos, en minúsculas y solo
    letras/números. Permite comparar el título de la playlist con el nombre
    del archivo ya descargado («NN - Título.mp3», saneado por yt-dlp) sin
    que importen signos, guiones, guiones bajos ni mayúsculas."""
    t = unicodedata.normalize("NFKD", title or "")
    t = "".join(c for c in t if not unicodedata.combining(c))
    t = re.sub(r"[^a-z0-9]+", " ", t.lower()).strip()
    return re.sub(r"\s+", " ", t)


DUR_MIN_DEFAULT = 60.0   # 1 min
DUR_MAX_DEFAULT = 420.0  # 7 min


def dur_range_secs(dmin_raw, dmax_raw):
    """Rango de duración válido en segundos. La interfaz manda minutos;
    valores ausentes o inválidos caen en el rango por defecto (1–7 min)."""
    try:
        dmin = float(dmin_raw) * 60
    except (TypeError, ValueError):
        dmin = DUR_MIN_DEFAULT
    try:
        dmax = float(dmax_raw) * 60
    except (TypeError, ValueError):
        dmax = DUR_MAX_DEFAULT
    dmin = max(0.0, dmin)
    dmax = max(dmin, dmax)
    return dmin, dmax


def parse_time_secs(value):
    """Acepta segundos ('90', '90.5'), 'm:ss' o 'h:mm:ss'. Vacío/inválido -> None."""
    if value is None:
        return None
    if isinstance(value, (int, float)):
        v = float(value)
        return v if v >= 0 else None
    s = str(value).strip()
    if not s:
        return None
    try:
        if ":" not in s:
            v = float(s)
            return v if v >= 0 else None
        parts = s.split(":")
        if len(parts) not in (2, 3):
            return None
        nums = [float(p) for p in parts]
        if any(n < 0 for n in nums):
            return None
        if len(parts) == 2:
            return nums[0] * 60 + nums[1]
        return nums[0] * 3600 + nums[1] * 60 + nums[2]
    except (TypeError, ValueError):
        return None


def normalize_trim(item: dict):
    """Devuelve (start, end) en segundos o (None, None) si no hay recorte válido.

    Un recorte válido exige al menos un extremo y, si están los dos, start < end.
    Si end supera la duración conocida, se recorta a la duración.
    """
    start = parse_time_secs(item.get("trim_start"))
    end = parse_time_secs(item.get("trim_end"))
    if start is None and end is None:
        return None, None
    if start is None:
        start = 0.0
    dur = item.get("duration")
    try:
        dur = float(dur) if dur is not None else None
    except (TypeError, ValueError):
        dur = None
    if end is not None and dur is not None and end > dur:
        end = dur
    if end is not None and end <= start:
        return None, None
    if start == 0.0 and (end is None or (dur is not None and end >= dur)):
        return None, None  # equivale a la canción completa
    return start, end


def trim_suffix(start, end) -> str:
    def fmt(v):
        if v is None:
            return "fin"
        total = int(round(v))
        return f"{total // 60}m{total % 60:02d}s"
    return f" [recorte {fmt(start)}-{fmt(end)}]"


def duration_in_range(duration, dmin: float, dmax: float) -> bool:
    """Sin duración conocida no se puede verificar el criterio: fuera."""
    if duration is None:
        return False
    try:
        d = float(duration)
    except (TypeError, ValueError):
        return False
    return dmin <= d <= dmax


def existing_title_keys(final_dir: Path) -> set:
    """Claves de título de los MP3 que ya están en la carpeta final."""
    keys = set()
    try:
        if final_dir.is_dir():
            for p in final_dir.glob("*.mp3"):
                name = re.sub(r"^\d+\s*-\s*", "", p.stem)
                k = title_key(name)
                if k:
                    keys.add(k)
    except OSError:
        pass
    return keys


def is_youtube_url(url: str) -> bool:
    if not url:
        return False
    u = url.strip()
    return any(host in u.lower() for host in YOUTUBE_HOST_HINTS)


TOPIC_MESSAGE = (
    "Este es un canal Topic de artista (los que YouTube Music crea solo, vía la "
    "distribuidora): no tiene una lista de canciones descargable ni pestaña de "
    "videos, por eso aquí no hay nada que descargar.\n"
    "Lo que sí funciona: abre el álbum o sencillo en YouTube Music y pega su "
    "enlace (playlist?list=…), pega una playlist normal, o pega el enlace de "
    "una canción suelta (watch?v=…)."
)
CHANNEL_EMPTY_MESSAGE = (
    "Ese enlace de canal no devolvió ninguna canción descargable (puede ser un "
    "canal sin videos públicos o sin pestaña de videos).\n"
    "Prueba con el enlace del álbum o de una playlist (playlist?list=…), o con "
    "el de una canción suelta (watch?v=…)."
)


def is_channel_url(url: str) -> bool:
    u = (url or "").lower()
    return any(k in u for k in ("/channel/", "/@", "/c/", "/user/")) and "list=" not in u


def is_topic_title(title: str) -> bool:
    return (title or "").strip().lower().endswith("- topic")


def empty_list_message(url: str, title: str) -> str:
    """Mensaje claro cuando una URL válida devuelve 0 canciones."""
    if is_topic_title(title):
        return TOPIC_MESSAGE
    if is_channel_url(url):
        return CHANNEL_EMPTY_MESSAGE
    return "La playlist está vacía o no es accesible (¿privada?)."


def tab_error_message(msg: str):
    """Traduce el error de yt-dlp de un canal sin esa pestaña, o None."""
    low = (msg or "").lower()
    if "does not have a" in low and "tab" in low:
        return TOPIC_MESSAGE
    return None


def playlist_info(url: str):
    # --flat-playlist: solo metadata, sin descargar nada.
    # Sirve para playlists, canales, perfiles (@handle) y tabs (/videos, /shorts).
    cmd = [sys.executable, "-m", "yt_dlp", "--flat-playlist", "-J", "--no-warnings", *JS_RUNTIME_ARGS, url]
    proc = subprocess.run(
        cmd, capture_output=True, text=True, encoding="utf-8",
        errors="replace", timeout=240,
    )
    if proc.returncode != 0:
        tail = (proc.stderr or proc.stdout or "").strip().splitlines()[-8:]
        raise RuntimeError("\n".join(tail) or "yt-dlp devolvió un error.")

    data = json.loads(proc.stdout)
    entries = data.get("entries")
    if entries is None:
        # URL de un video suelto: lo envolvemos como lista de 1
        entries = [data] if data.get("id") else []

    items = []

    def collect(node_list, tab_name: str | None = None):
        for e in node_list or []:
            if not e:
                continue
            nested = e.get("entries")
            if isinstance(nested, list):
                # Es una pestaña (Videos / Shorts) o sub-playlist: aplanar
                collect(nested, tab_name=e.get("title") or tab_name)
                continue
            vid = e.get("id") or (e.get("url") or "").split("v=")[-1].split("&")[0]
            if not vid:
                continue
            raw_title = e.get("title") or ""
            unavailable = (not raw_title.strip()) or raw_title.startswith(("[Private", "[Deleted"))
            items.append({
                "id": vid,
                "title": raw_title.strip() or "(sin título)",
                "uploader": e.get("uploader") or e.get("channel") or e.get("channel_id") or "",
                "duration": e.get("duration"),
                "thumbnail": f"https://i.ytimg.com/vi/{vid}/mqdefault.jpg",
                "unavailable": unavailable,
                "tab": tab_name or "",
            })

    collect(entries)

    # Reindexar tras aplanar (canales traen tabs Videos + Shorts)
    for i, it in enumerate(items, start=1):
        it["index"] = i

    lowered = (url or "").lower()
    if "list=" in lowered:
        kind = "playlist"
    elif any(k in lowered for k in ("/@", "/channel/", "/c/", "/user/", "music.youtube.com/@")):
        kind = "canal"
    else:
        kind = "playlist"

    title_out = data.get("title") or data.get("channel") or "Playlist"
    return {
        "title": title_out,
        "uploader": data.get("uploader") or data.get("channel") or "",
        "count": len(items),
        "kind": kind,
        "items": items,
        "is_topic": is_topic_title(title_out) or is_topic_title(data.get("channel") or ""),
        "is_channel": is_channel_url(url),
    }


def artist_from_topic_title(title: str) -> str:
    """«SawHellSilent Beats - Topic» -> «SawHellSilent Beats»."""
    t = (title or "").strip()
    if t.lower().endswith("- topic"):
        t = t[: -len("- topic")].strip()
    return t


def search_artist_items(artist: str) -> list:
    """Todas las canciones de un artista Topic, vía búsqueda de YouTube.

    Los canales Topic no tienen lista propia ni pestaña de videos, pero sus
    canciones sí aparecen en el buscador con el canal «<artista> - Topic».
    Se filtra por ese canal exacto (comparación normalizada) para no colar
    canciones de otros artistas, y se deduplica por id de video.
    """
    if not artist:
        return []
    query = f"ytsearchall:{artist}"
    cmd = [sys.executable, "-m", "yt_dlp", "--flat-playlist", "-J", "--no-warnings", *JS_RUNTIME_ARGS, query]
    proc = subprocess.run(
        cmd, capture_output=True, text=True, encoding="utf-8",
        errors="replace", timeout=240,
    )
    if proc.returncode != 0:
        return []
    data = json.loads(proc.stdout)
    wanted = {title_key(artist), title_key(f"{artist} - Topic")}
    items = []
    seen = set()
    for e in data.get("entries") or []:
        if not e:
            continue
        uploader = e.get("uploader") or e.get("channel") or ""
        if title_key(uploader) not in wanted:
            continue
        vid = e.get("id") or (e.get("url") or "").split("v=")[-1].split("&")[0]
        if not vid or vid in seen:
            continue
        seen.add(vid)
        raw_title = (e.get("title") or "").strip()
        unavailable = (not raw_title) or raw_title.startswith(("[Private", "[Deleted"))
        items.append({
            "id": vid,
            "title": raw_title or "(sin título)",
            "uploader": uploader,
            "duration": e.get("duration"),
            "thumbnail": f"https://i.ytimg.com/vi/{vid}/mqdefault.jpg",
            "unavailable": unavailable,
            "tab": "",
        })
    for i, it in enumerate(items, start=1):
        it["index"] = i
    return items


def search_items(query: str) -> list:
    """Buscador interno (v1.9): resultados de YouTube para un texto libre.

    Devuelve hasta 30 canciones/vídeos con la misma forma de item que
    playlist_info(), sin filtrar por canal: quien busca elige qué bajar.
    """
    q = (query or "").strip()
    if not q:
        return []
    cmd = [sys.executable, "-m", "yt_dlp", "--flat-playlist", "-J", "--no-warnings",
           *JS_RUNTIME_ARGS, f"ytsearch30:{q}"]
    proc = subprocess.run(
        cmd, capture_output=True, text=True, encoding="utf-8",
        errors="replace", timeout=240,
    )
    if proc.returncode != 0:
        tail = (proc.stderr or proc.stdout or "").strip().splitlines()[-8:]
        raise RuntimeError("\n".join(tail) or "yt-dlp devolvió un error.")
    data = json.loads(proc.stdout)
    items = []
    seen = set()
    for e in data.get("entries") or []:
        if not e:
            continue
        vid = e.get("id") or (e.get("url") or "").split("v=")[-1].split("&")[0]
        if not vid or vid in seen:
            continue
        seen.add(vid)
        raw_title = (e.get("title") or "").strip()
        unavailable = (not raw_title) or raw_title.startswith(("[Private", "[Deleted"))
        items.append({
            "id": vid,
            "title": raw_title or "(sin título)",
            "uploader": e.get("uploader") or e.get("channel") or "",
            "duration": e.get("duration"),
            "thumbnail": f"https://i.ytimg.com/vi/{vid}/mqdefault.jpg",
            "unavailable": unavailable,
            "tab": "",
        })
    for i, it in enumerate(items, start=1):
        it["index"] = i
    return items


# --- Discografía oficial del artista (sin el tope de 20 del buscador) ---
# Se usa la API interna (Innertube) del cliente web de YouTube Music, solo
# con la librería estándar. La clave pública del cliente WEB_REMIX NO se
# guarda en el código: se lee en tiempo de ejecución desde la propia
# página de music.youtube.com, que es donde viaja publicada, y se cachea.
_YTMUSIC_API_KEY_CACHE = None


def _ytmusic_api_key() -> str:
    global _YTMUSIC_API_KEY_CACHE
    if _YTMUSIC_API_KEY_CACHE:
        return _YTMUSIC_API_KEY_CACHE
    req = urllib.request.Request(
        "https://music.youtube.com/",
        headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                               "AppleWebKit/537.36 (KHTML, like Gecko) "
                               "Chrome/120.0 Safari/537.36",
                 "Accept-Language": "en-US,en;q=0.9"},
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        html = r.read().decode("utf-8", "ignore")
    m = re.search(r'"INNERTUBE_API_KEY"\s*:\s*"([^"]+)"', html)
    if not m:
        raise RuntimeError("No se pudo leer la clave pública de YouTube Music")
    _YTMUSIC_API_KEY_CACHE = m.group(1)
    return _YTMUSIC_API_KEY_CACHE


YTMUSIC_CTX = {"context": {"client": {"clientName": "WEB_REMIX",
                                      "clientVersion": "1.20241127.01.00",
                                      "hl": "en", "gl": "US"}}}


def _ytm_browse(payload_extra: dict):
    payload = dict(YTMUSIC_CTX)
    payload.update(payload_extra)
    req = urllib.request.Request(
        f"https://music.youtube.com/youtubei/v1/browse?key={_ytmusic_api_key()}",
        data=json.dumps(payload).encode(),
        headers={"Content-Type": "application/json", "User-Agent": "Mozilla/5.0",
                 "Origin": "https://music.youtube.com"},
    )
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode("utf-8"))


def _find_values(obj, key: str, out: list):
    if isinstance(obj, dict):
        for k, v in obj.items():
            if k == key:
                out.append(v)
            _find_values(v, key, out)
    elif isinstance(obj, list):
        for v in obj:
            _find_values(v, key, out)


def _continuation_token(data) -> str | None:
    toks = []
    _find_values(data, "nextContinuationData", toks)
    for t in toks:
        if isinstance(t, dict) and t.get("continuation"):
            return t["continuation"]
    rends = []
    _find_values(data, "continuationItemRenderer", rends)
    for r in rends:
        try:
            tok = r["continuationEndpoint"]["continuationCommand"]["token"]
            if tok:
                return tok
        except (KeyError, TypeError):
            continue
    return None


def extract_channel_id(url: str) -> str | None:
    m = re.search(r"(UC[0-9A-Za-z_-]{22})", url or "")
    return m.group(1) if m else None


def discography_release_ids(channel_id: str) -> list:
    """IDs de lanzamientos (MPRE…) de la discografía oficial del artista."""
    artist_page = _ytm_browse({"browseId": channel_id})
    # El botón «ver discografía» de la página del artista: MPAD<canal> + params
    endpoints = []
    _find_values(artist_page, "browseEndpoint", endpoints)
    mpad_id = f"MPAD{channel_id}"
    params = None
    for ep in endpoints:
        if isinstance(ep, dict) and ep.get("browseId") == mpad_id and ep.get("params"):
            params = ep["params"]
            break
    if params is None:
        return []
    releases = []
    seen = set()

    def collect(data):
        bids = []
        _find_values(data, "browseId", bids)
        for b in bids:
            if isinstance(b, str) and b.startswith("MPRE") and b not in seen:
                seen.add(b)
                releases.append(b)

    data = _ytm_browse({"browseId": mpad_id, "params": params})
    collect(data)
    # Seguir continuaciones por si la discografía es muy larga
    for _ in range(10):
        tok = _continuation_token(data)
        if not tok:
            break
        data = _ytm_browse({"continuation": tok})
        before = len(releases)
        collect(data)
        if len(releases) == before and not _continuation_token(data):
            break
    return releases


def _release_playlist_id(mpre: str) -> str | None:
    data = _ytm_browse({"browseId": mpre})
    pids = []
    _find_values(data, "playlistId", pids)
    for p in pids:
        if isinstance(p, str) and p.startswith("OLAK"):
            return p
    return None


def discography_items(channel_id: str):
    """(items, n_lanzamientos): todas las pistas de la discografía oficial.

    Sin el tope de 20 del buscador: cada lanzamiento aporta su playlist
    completa y las pistas se juntan sin duplicadas, en orden de lanzamiento.
    """
    releases = discography_release_ids(channel_id)
    if not releases:
        return [], 0

    def olak_of(mpre):
        try:
            return _release_playlist_id(mpre)
        except Exception:
            return None

    with ThreadPoolExecutor(max_workers=4) as ex:
        olaks = list(ex.map(olak_of, releases))

    def tracks_of(olak):
        if not olak:
            return []
        try:
            info = playlist_info(f"https://music.youtube.com/playlist?list={olak}")
            return info.get("items") or []
        except Exception:
            return []

    with ThreadPoolExecutor(max_workers=4) as ex:
        per_release = list(ex.map(tracks_of, olaks))

    items = []
    seen = set()
    for tracks in per_release:
        for it in tracks:
            vid = it.get("id")
            if vid and vid not in seen:
                seen.add(vid)
                items.append(it)
    for i, it in enumerate(items, start=1):
        it["index"] = i
    return items, len(releases)


def new_job(playlist_title: str, out_dir: str, total: int) -> dict:
    job = {
        "id": uuid.uuid4().hex[:10],
        "title": playlist_title,
        "out_dir": out_dir,
        "status": "descargando",
        "total": total,
        "done": 0,
        "failed": 0,
        "skipped": 0,
        "current": "",
        "percent": 0.0,
        "created": time.time(),
        "finished": None,
        "log": deque(maxlen=400),
        "cancel": threading.Event(),
        "proc": None,
        "procs": [],
        "active": {},
        "lock": threading.Lock(),
        "results": [],
        "items": [],
        "quality": "320K",
        "dmin": DUR_MIN_DEFAULT,
        "dmax": DUR_MAX_DEFAULT,
        "base_dir": out_dir,
        "cookies_file": None,
    }
    with JOBS_LOCK:
        JOBS[job["id"]] = job
    return job


def job_public(job: dict) -> dict:
    return {
        "id": job["id"],
        "title": job["title"],
        "out_dir": job["out_dir"],
        "status": job["status"],
        "total": job["total"],
        "done": job["done"],
        "failed": job["failed"],
        "skipped": job.get("skipped", 0),
        "current": job["current"],
        "percent": round(job["percent"], 1),
        "created": job["created"],
        "finished": job["finished"],
        "log": list(job["log"])[-120:],
        "results": job["results"],
    }


def log_job(job: dict, line: str):
    line = (line or "").rstrip()
    if line:
        job["log"].append(line)


MAX_ATTEMPTS = 3
RETRY_DELAY_SECS = 3


def download_job(job: dict, items: list, quality: str, base_dir: str, cookies_file: str | None):
    lock = job["lock"]
    total = len(items)
    opts = job.get("opts") or {}
    parallel = max(1, min(6, int(opts.get("parallel") or MAX_PARALLEL)))
    titles = {it["id"]: (it.get("title") or it["id"]) for it in items}
    try:
        base = Path(base_dir).expanduser() if base_dir else DEFAULT_DOWNLOAD_DIR
        final_dir = base / sanitize_filename(job["title"], "Playlist")
        final_dir.mkdir(parents=True, exist_ok=True)
        job["out_dir"] = str(final_dir)
        log_job(job, f"Carpeta de destino: {final_dir} ({parallel} en paralelo)")
        # Criterios automáticos: lo que ya esté en la carpeta no se descarga
        # otra vez, y solo entran las canciones dentro del rango de duración
        # (salvo que la canción venga forzada a mano).
        dmin = job.get("dmin", DUR_MIN_DEFAULT)
        dmax = job.get("dmax", DUR_MAX_DEFAULT)
        range_label = f"{dmin / 60:g}–{dmax / 60:g} min"
        existing_keys = existing_title_keys(final_dir)
        if existing_keys:
            log_job(job, f"{len(existing_keys)} MP3 ya están en la carpeta: se saltan salvo las forzadas")

        cookies_args = []
        if cookies_file:
            cpath = Path(cookies_file).expanduser()
            if cpath.is_file():
                cookies_args = ["--cookies", str(cpath)]
                log_job(job, f"Usando cookies: {cpath}")
            else:
                log_job(job, f"Aviso: no existe el archivo de cookies: {cpath}")

        def refresh_live_locked():
            act = job["active"]
            job["percent"] = round(sum(act.values()), 1)
            names = [titles.get(v, v) for v in act]
            txt = " · ".join(names)
            job["current"] = txt[:140] + ("…" if len(txt) > 140 else "")

        def one(item, pos):
            vid = item["id"]
            title = item.get("title") or vid
            trim_start, trim_end = normalize_trim(item)
            has_trim = trim_start is not None
            if job["cancel"].is_set():
                return
            if not item.get("force") and not has_trim and title_key(title) in existing_keys:
                log_job(job, f"Ya la tienes, saltada: {title}")
                with lock:
                    job["skipped"] += 1
                    job["results"].append({"id": vid, "title": title, "status": "saltada"})
                return
            if not item.get("force") and not has_trim and not duration_in_range(item.get("duration"), dmin, dmax):
                log_job(job, f"Fuera de rango ({range_label}), saltada: {title}")
                with lock:
                    job["skipped"] += 1
                    job["results"].append({"id": vid, "title": title, "status": "rango"})
                return
            try:
                track_no = int(item.get("num") or pos)
            except (TypeError, ValueError):
                track_no = pos
            suffix = trim_suffix(trim_start, trim_end) if has_trim else ""
            outtmpl = str(final_dir / f"{track_no:02d} - %(title)s{suffix}.%(ext)s")
            trim_args = []
            if has_trim:
                end_txt = "" if trim_end is None else f"{trim_end:g}"
                section = f"*{trim_start:g}-{end_txt}"
                # --download-sections baja SOLO ese tramo (no la canción entera)
                # y --force-keyframes-at-cuts hace el corte exacto, no por keyframe.
                trim_args = ["--download-sections", section, "--force-keyframes-at-cuts"]
                log_job(job, f"Recorte: {trim_start:g}s–{trim_end if trim_end is not None else 'fin'}s en: {title}")
            # Formato (v2.0): MP3 con calidad, FLAC/WAV sin pérdida u
            # ORIGINAL sin convertir. Los filtros (silencios/volumen) van
            # en la misma pasada de ffmpeg de la extracción vía
            # --postprocessor-args (verificado con yt-dlp 2026.12).
            # OJO: el alcance debe ser «ExtractAudio»: con «ffmpeg» los
            # filtros también caen en los pasos de metadatos/portada, que
            # van con -c copy y ffmpeg los rechaza (error verificado).
            fmt = (quality or "320K").upper()
            if fmt == "ORIGINAL":
                format_args = ["-f", "bestaudio/best"]
            elif fmt in ("FLAC", "WAV"):
                format_args = ["-x", "--audio-format", fmt.lower()]
            else:
                format_args = ["-x", "--audio-format", "mp3", "--audio-quality", fmt]
            if fmt != "ORIGINAL":
                af = []
                if opts.get("cut_silence"):
                    af.append(SILENCE_AF)
                if opts.get("normalize"):
                    af.append(LOUDNORM_AF)
                if af:
                    format_args += ["--postprocessor-args", "ExtractAudio:-af " + ",".join(af)]
            cmd = [
                sys.executable, "-m", "yt_dlp", *JS_RUNTIME_ARGS, *cookies_args, *trim_args,
                *format_args,
                "--embed-metadata", "--embed-thumbnail",
                "--ffmpeg-location", FFMPEG_PATH,
                "--newline", "--no-colors", "--no-playlist", "--windows-filenames",
                "-o", outtmpl, f"https://www.youtube.com/watch?v={vid}",
            ]
            try:
                with lock:
                    job["active"][vid] = 0.0
                    refresh_live_locked()
                log_job(job, f"[{pos}/{total}] Descargando: {title}")
                success = False
                last_code = None
                for attempt in range(1, MAX_ATTEMPTS + 1):
                    if job["cancel"].is_set():
                        break
                    if attempt > 1:
                        log_job(job, f"Reintento {attempt}/{MAX_ATTEMPTS}: {title}")
                    try:
                        proc = subprocess.Popen(
                            cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, encoding="utf-8", errors="replace",
                            stdin=subprocess.DEVNULL,
                        )
                    except OSError as exc:
                        last_code = -1
                        log_job(job, f"No se pudo lanzar yt-dlp: {exc}")
                        break
                    with lock:
                        job["procs"].append(proc)
                    for raw in proc.stdout:
                        line = raw.rstrip()
                        if not line:
                            continue
                        m = re.search(r"(\d+(?:\.\d+)?)%", line)
                        if m:
                            try:
                                with lock:
                                    if vid in job["active"]:
                                        job["active"][vid] = float(m.group(1))
                                        refresh_live_locked()
                            except ValueError:
                                pass
                        if ("[download]" in line or "[ExtractAudio]" in line or
                                "Destination" in line or "WARNING" in line or "ERROR" in line):
                            log_job(job, line)
                    proc.wait()
                    last_code = proc.returncode
                    with lock:
                        job["procs"] = [p for p in job["procs"] if p is not proc]
                    if job["cancel"].is_set():
                        break
                    if last_code == 0:
                        success = True
                        break
                    if attempt < MAX_ATTEMPTS:
                        log_job(job, f"Fallo intento {attempt}/{MAX_ATTEMPTS} ({last_code}): {title}. Reintentando en {RETRY_DELAY_SECS}s…")
                        if job["cancel"].wait(RETRY_DELAY_SECS):
                            break
            except Exception as exc:
                log_job(job, f"Error inesperado en {title}: {exc}")
                success = False
                last_code = -1
            finally:
                with lock:
                    job["active"].pop(vid, None)
                    refresh_live_locked()
            if job["cancel"].is_set():
                log_job(job, f"Cancelado por el usuario en: {title}")
                with lock:
                    job["results"].append({"id": vid, "title": title, "status": "cancelado"})
                    if job.get("status") == "descargando":
                        job["status"] = "cancelado"
                return
            with lock:
                if success:
                    job["done"] += 1
                    if not has_trim:
                        existing_keys.add(title_key(title))
                    job["results"].append({"id": vid, "title": title, "status": "ok"})
                else:
                    job["failed"] += 1
                    job["results"].append({"id": vid, "title": title, "status": "error"})
            if success and opts.get("lyrics"):
                produced = _produced_file(final_dir, track_no, suffix)
                if produced is not None:
                    embed_lyrics_into(job, produced, item)
            log_job(job, f"{'OK' if success else f'ERROR ({last_code}) tras {MAX_ATTEMPTS} intentos'}: {title}")

        with ThreadPoolExecutor(max_workers=min(parallel, max(1, total))) as ex:
            list(ex.map(one, items, range(1, total + 1)))

        with lock:
            if job.get("status") == "descargando":
                if job["cancel"].is_set():
                    job["status"] = "cancelado"
                else:
                    job["status"] = "completado" if job["failed"] == 0 else "completado con errores"
            job["finished"] = time.time()
        # Historial persistente (v2.0): el trabajo queda guardado en disco.
        _history_add(job)
        # Limpieza: si yt-dlp no pudo incrustar la portada, la deja suelta (.webp/.jpg).
        # Se borran esas imágenes; los .mp3 no se tocan.
        try:
            out = job.get("out_dir")
            if out:
                leftovers = [p for ext in ("*.webp", "*.jpg", "*.jpeg", "*.png")
                             for p in Path(out).glob(ext) if p.is_file()]
                for p in leftovers:
                    try:
                        p.unlink()
                    except OSError:
                        pass
                if leftovers:
                    log_job(job, f"Limpieza: {len(leftovers)} portada(s) suelta(s) eliminada(s)")
        except Exception as exc:
            log_job(job, f"Aviso: no se pudo limpiar portadas sueltas: {exc}")
        job["current"] = ""
    except Exception as exc:  # nunca tumbar el servidor por un job
        job["status"] = "error"
        log_job(job, f"Error inesperado: {exc}")
    finally:
        job["finished"] = time.time()
        job["proc"] = None
        try:
            with job["lock"]:
                job["procs"] = []
                job["active"] = {}
                job["percent"] = 100.0 if job.get("status") != "descargando" else job.get("percent", 0.0)
                job["current"] = ""
        except Exception:
            pass
        try:
            tmp = job.get("temp_cookies")
            if tmp:
                try:
                    os.unlink(tmp)
                except OSError:
                    pass
        except Exception:
            pass
        purge_jobs()


@app.get("/")
def index():
    return send_from_directory(STATIC_DIR, "index.html")


@app.get("/api/health")
def health():
    return jsonify({"ok": True, "version": APP_VERSION, "ffmpeg": FFMPEG_PATH, "deno": DENO_PATH, "default_dir": str(DEFAULT_DOWNLOAD_DIR)})


@app.get("/api/playlist")
def api_playlist():
    url = (request.args.get("url") or "").strip()
    if not is_youtube_url(url):
        return jsonify({"error": "Introduce una URL válida de YouTube o YouTube Music."}), 400
    try:
        info = playlist_info(url)
    except subprocess.TimeoutExpired:
        return jsonify({"error": "Tiempo de espera agotado al leer la playlist."}), 504
    except json.JSONDecodeError:
        return jsonify({"error": "No se pudo interpretar la respuesta de yt-dlp."}), 502
    except RuntimeError as exc:
        msg = str(exc)
        tab_msg = tab_error_message(msg)
        if tab_msg:
            return jsonify({"error": tab_msg, "topic": True}), 400
        if "Sign in" in msg or "cookies" in msg.lower():
            msg += "\nLa playlist puede requerir inicio de sesión: exporta cookies.txt de tu navegador y usa el campo de cookies."
        return jsonify({"error": msg}), 502
    if not info["items"]:
        # Canal Topic / de artista sin lista propia: armar la lista buscando
        # todas las canciones del artista (filtradas por su canal Topic).
        if info.get("is_topic") or info.get("is_channel"):
            artist = artist_from_topic_title(info.get("title") or "")
            found = []
            n_releases = 0
            # Vía principal (v1.7, sin tope): la discografía oficial del artista
            channel_id = extract_channel_id(url)
            if channel_id:
                try:
                    found, n_releases = discography_items(channel_id)
                except Exception:
                    found, n_releases = [], 0
            # Respaldo (v1.6): búsqueda por nombre, filtrada por el canal Topic
            if not found and artist and artist.lower() not in ("playlist", "channel", "canal"):
                try:
                    found = search_artist_items(artist)
                except Exception:
                    found = []
            if found:
                info["items"] = found
                info["title"] = artist
                info["count"] = len(found)
                if n_releases:
                    info["kind"] = "artista-discografia"
                    info["note"] = (f"Canal Topic sin lista propia: {len(found)} canciones "
                                    f"de {artist} desde su discografía oficial "
                                    f"({n_releases} lanzamientos), sin tope, todas de una.")
                else:
                    info["kind"] = "artista-topic"
                    info["note"] = (f"Canal Topic sin lista propia: {len(found)} canciones "
                                    f"de {artist} encontradas por búsqueda, todas de una.")
            elif info.get("is_topic"):
                return jsonify({"error": TOPIC_MESSAGE, "topic": True}), 400
            else:
                return jsonify({"error": empty_list_message(url, info.get("title") or "")}), 404
        else:
            return jsonify({"error": empty_list_message(url, info.get("title") or "")}), 404
    _mark_criteria(info, request.args.get("dir"), request.args.get("dmin"), request.args.get("dmax"))
    return jsonify(info)


def _mark_criteria(info: dict, base_dir: str | None, dmin_raw, dmax_raw) -> None:
    """Criterios automáticos sobre una lista ya leída: marca en cada item
    «exists» (ya está el MP3 en la carpeta destino) e «in_range» (duración
    dentro del rango), y deja los contadores en el info."""
    base = Path(base_dir).expanduser() if (base_dir or "").strip() else DEFAULT_DOWNLOAD_DIR
    keys = existing_title_keys(base / sanitize_filename(info["title"], "Playlist"))
    dmin, dmax = dur_range_secs(dmin_raw, dmax_raw)
    n_existing = 0
    n_out = 0
    for it in info["items"]:
        it["exists"] = title_key(it.get("title")) in keys
        if it["exists"]:
            n_existing += 1
        it["in_range"] = duration_in_range(it.get("duration"), dmin, dmax)
        if not it["in_range"] and not it.get("unavailable"):
            n_out += 1
    info["existing_count"] = n_existing
    info["out_count"] = n_out
    info["dur_min"] = dmin
    info["dur_max"] = dmax


@app.get("/api/search")
def api_search():
    """Buscador interno (v1.9): texto libre -> lista de resultados."""
    q = (request.args.get("q") or "").strip()
    if not q:
        return jsonify({"error": "Escribe un artista o una canción para buscar."}), 400
    try:
        items = search_items(q)
    except subprocess.TimeoutExpired:
        return jsonify({"error": "Tiempo de espera agotado al buscar."}), 504
    except json.JSONDecodeError:
        return jsonify({"error": "No se pudo interpretar la respuesta de yt-dlp."}), 502
    except RuntimeError as exc:
        return jsonify({"error": str(exc)}), 502
    if not items:
        return jsonify({"error": f"Sin resultados para «{q}»."}), 404
    info = {
        "title": f"Búsqueda · {q}",
        "uploader": "",
        "count": len(items),
        "kind": "busqueda",
        "items": items,
    }
    _mark_criteria(info, request.args.get("dir"), request.args.get("dmin"), request.args.get("dmax"))
    return jsonify(info)


# --- v2.0: letras (LRCLIB), historial persistente y motor actualizable ---

SILENCE_AF = (
    "silenceremove=start_periods=1:start_threshold=-50dB:start_silence=0.3,"
    "areverse,"
    "silenceremove=start_periods=1:start_threshold=-50dB:start_silence=0.3,"
    "areverse"
)
LOUDNORM_AF = "loudnorm=I=-14:TP=-1.5:LRA=11"
AUDIO_EXTS = (".mp3", ".flac", ".wav", ".opus", ".m4a", ".webm", ".ogg")


def _produced_file(final_dir: Path, track_no: int, suffix: str):
    """El archivo que yt-dlp dejó para esta pista (ext según el formato)."""
    cands = [p for p in final_dir.glob(f"{track_no:02d} - *")
             if p.is_file() and p.suffix.lower() in AUDIO_EXTS]
    if suffix:
        exact = [p for p in cands if p.stem.endswith(suffix)]
        if exact:
            return exact[0]
    return cands[0] if cands else None


def _clean_song_title(title: str) -> str:
    t = re.sub(r"\s*[\(\[][^\)\]]*(official|video|audio|lyric|mv|hd|4k)[^\)\]]*[\)\]]", "", title or "", flags=re.I)
    return re.sub(r"\s+", " ", t).strip(" -·")


def _clean_artist(uploader: str) -> str:
    a = (uploader or "").strip()
    if a.lower().endswith("- topic"):
        a = a[: -len("- topic")].strip()
    return a


def fetch_lyrics(title: str, artist: str, duration) -> str | None:
    """Letra desde LRCLIB (sin clave): exacta por duración o por búsqueda.
    Devuelve la letra plana (sin marcas de tiempo) o None."""
    import urllib.parse

    def _ask(url: str):
        req = urllib.request.Request(url, headers={"User-Agent": "YTMusic-MP3/2.0"})
        with urllib.request.urlopen(req, timeout=15) as resp:
            return json.loads(resp.read().decode("utf-8", "replace"))

    def _plain(entry) -> str | None:
        if not isinstance(entry, dict) or entry.get("instrumental"):
            return None
        plain = (entry.get("plainLyrics") or "").strip()
        if plain:
            return plain
        synced = (entry.get("syncedLyrics") or "").strip()
        if synced:
            lines = [re.sub(r"^\[[^\]]*\]\s*", "", ln).strip() for ln in synced.splitlines()]
            text = "\n".join(ln for ln in lines if ln).strip()
            return text or None
        return None

    base = "https://lrclib.net/api"
    try:
        if artist and duration:
            q = urllib.parse.urlencode({
                "track_name": title, "artist_name": artist,
                "duration": int(float(duration)),
            })
            got = _plain(_ask(f"{base}/get?{q}"))
            if got:
                return got
    except Exception:
        pass
    try:
        q = urllib.parse.urlencode({"track_name": title, "artist_name": artist})
        results = _ask(f"{base}/search?{q}")
        if isinstance(results, list):
            for entry in results[:5]:
                got = _plain(entry)
                if got:
                    return got
    except Exception:
        pass
    return None


def embed_lyrics_into(job: dict, path: Path, item: dict) -> None:
    """Busca la letra y la incrusta en el archivo con ffmpeg (-c copy)."""
    title = _clean_song_title(item.get("title") or "")
    artist = _clean_artist(item.get("uploader") or "")
    if not title:
        return
    try:
        lyrics = fetch_lyrics(title, artist, item.get("duration"))
    except Exception:
        lyrics = None
    if not lyrics:
        log_job(job, f"Sin letra encontrada en LRCLIB: {title}")
        return
    tmp = path.with_name(path.stem + ".letra" + path.suffix)
    try:
        proc = subprocess.run(
            [FFMPEG_PATH, "-y", "-i", str(path), "-c", "copy",
             "-metadata", f"lyrics={lyrics}", str(tmp)],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120,
        )
        if proc.returncode == 0 and tmp.is_file() and tmp.stat().st_size > 0:
            tmp.replace(path)
            log_job(job, f"Letra incrustada: {title}")
        else:
            tmp.unlink(missing_ok=True)
            log_job(job, f"No se pudo incrustar la letra: {title}")
    except Exception as exc:
        log_job(job, f"Letra: error al incrustar en {title}: {exc}")
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass


HISTORY_PATH = Path(__file__).resolve().parent / "history.json"
_HISTORY_LOCK = threading.Lock()


def _history_load() -> list:
    try:
        data = json.loads(HISTORY_PATH.read_text(encoding="utf-8"))
        return data if isinstance(data, list) else []
    except (OSError, ValueError):
        return []


def _history_add(job: dict) -> None:
    try:
        items_by_id = {str(it.get("id")): it for it in (job.get("items") or [])}
        entry = {
            "id": job.get("id"),
            "ts": job.get("finished") or time.time(),
            "title": job.get("title") or "Playlist",
            "out_dir": job.get("out_dir") or "",
            "format": job.get("quality") or "320K",
            "opts": {k: (job.get("opts") or {}).get(k) for k in ("normalize", "cut_silence", "lyrics", "parallel")},
            "status": job.get("status") or "",
            "total": job.get("total") or 0,
            "done": job.get("done") or 0,
            "failed": job.get("failed") or 0,
            "skipped": job.get("skipped") or 0,
            "items": [
                {
                    "id": r.get("id"),
                    "title": r.get("title"),
                    "status": r.get("status"),
                    "num": (items_by_id.get(str(r.get("id"))) or {}).get("num"),
                    "uploader": (items_by_id.get(str(r.get("id"))) or {}).get("uploader") or "",
                    "duration": (items_by_id.get(str(r.get("id"))) or {}).get("duration"),
                }
                for r in (job.get("results") or [])
            ],
        }
        with _HISTORY_LOCK:
            entries = _history_load()
            entries.insert(0, entry)
            HISTORY_PATH.write_text(json.dumps(entries[:50], ensure_ascii=False, indent=1), encoding="utf-8")
    except Exception:
        pass


@app.get("/api/history")
def api_history():
    return jsonify({"entries": _history_load()})


@app.delete("/api/history")
def api_history_clear():
    with _HISTORY_LOCK:
        try:
            HISTORY_PATH.unlink(missing_ok=True)
        except OSError:
            pass
    return jsonify({"ok": True})


@app.post("/api/history/<hid>/redownload")
def api_history_redownload(hid):
    entry = next((e for e in _history_load() if e.get("id") == hid), None)
    if not entry:
        return jsonify({"error": "Entrada de historial no encontrada."}), 404
    failed = [it for it in (entry.get("items") or []) if it.get("status") == "error" and it.get("id")]
    if not failed:
        return jsonify({"error": "Ese trabajo no tuvo errores que reintentar."}), 400
    title = entry.get("title") or "Playlist"
    out_dir = entry.get("out_dir") or ""
    base_dir = str(Path(out_dir).parent) if out_dir and Path(out_dir).name == sanitize_filename(title, "Playlist") else (out_dir or str(DEFAULT_DOWNLOAD_DIR))
    clean_items = []
    for pos, it in enumerate(failed, start=1):
        clean_items.append({
            "id": str(it["id"]), "title": str(it.get("title") or it["id"]),
            "num": it.get("num") if isinstance(it.get("num"), int) else pos,
            "force": True, "duration": it.get("duration"),
            "uploader": it.get("uploader") or "", "trim_start": None, "trim_end": None,
        })
    fmt = str(entry.get("format") or "320K").upper()
    if fmt not in {"128K", "192K", "256K", "320K", "FLAC", "WAV", "ORIGINAL"}:
        fmt = "320K"
    job = new_job(sanitize_filename(title), base_dir, len(clean_items))
    job["items"] = [dict(it) for it in clean_items]
    job["quality"] = fmt
    job["opts"] = dict(entry.get("opts") or {})
    job["base_dir"] = base_dir
    log_job(job, f"Reintento desde el historial de {len(clean_items)} error(es) de «{title}»")
    threading.Thread(
        target=download_job,
        args=(job, clean_items, fmt, base_dir, None),
        daemon=True,
    ).start()
    return jsonify({"job_id": job["id"], "count": len(clean_items)})


_ENGINE_STATE = {"running": False, "ok": None, "message": "", "version": None}


def _ytdlp_version() -> str | None:
    try:
        proc = subprocess.run(
            [sys.executable, "-m", "yt_dlp", "--version"],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
        )
        return (proc.stdout or "").strip() or None
    except Exception:
        return None


@app.get("/api/engine")
def api_engine():
    return jsonify({"current": _ytdlp_version(), **_ENGINE_STATE})


@app.post("/api/engine/update")
def api_engine_update():
    if _ENGINE_STATE["running"]:
        return jsonify({"error": "Ya hay una actualización del motor en curso."}), 409

    def _run():
        _ENGINE_STATE.update({"running": True, "ok": None, "message": "Actualizando yt-dlp…"})
        try:
            proc = subprocess.run(
                [sys.executable, "-m", "pip", "install", "--upgrade", "yt-dlp"],
                capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=600,
            )
            ver = _ytdlp_version()
            _ENGINE_STATE["version"] = ver
            if proc.returncode == 0:
                _ENGINE_STATE.update({"ok": True, "message": f"Motor actualizado: yt-dlp {ver or ''}".strip()})
            else:
                tail = (proc.stderr or proc.stdout or "").strip().splitlines()[-3:]
                _ENGINE_STATE.update({"ok": False, "message": "pip falló: " + " ".join(tail)})
        except Exception as exc:
            _ENGINE_STATE.update({"ok": False, "message": f"No se pudo actualizar: {exc}"})
        finally:
            _ENGINE_STATE["running"] = False

    threading.Thread(target=_run, daemon=True).start()
    return jsonify({"ok": True, "running": True})


@app.post("/api/download")
def api_download():
    payload = request.get_json(silent=True) or {}
    items = payload.get("items") or []
    # Formato (v2.0): calidades MP3 de siempre + FLAC/WAV sin pérdida +
    # ORIGINAL (el audio tal cual viene, sin convertir).
    quality = str(payload.get("format") or payload.get("quality") or "320K").upper()
    if quality not in {"128K", "192K", "256K", "320K", "FLAC", "WAV", "ORIGINAL"}:
        quality = "320K"
    try:
        parallel = max(1, min(6, int(payload.get("parallel") or 0)))
    except (TypeError, ValueError):
        parallel = MAX_PARALLEL
    opts = {
        "normalize": bool(payload.get("normalize")),
        "cut_silence": bool(payload.get("cut_silence")),
        "lyrics": bool(payload.get("lyrics")),
        "parallel": parallel,
    }
    playlist_title = str(payload.get("playlist_title") or "Playlist")
    base_dir = str(payload.get("out_dir") or "").strip()
    cookies_file = str(payload.get("cookies_file") or "").strip() or None
    cookies_content = str(payload.get("cookies_content") or "")
    temp_cookies = None
    if cookies_content.strip():
        if len(cookies_content) > 2_000_000:
            return jsonify({"error": "cookies.txt demasiado grande (máx 2 MB)."}), 400
        try:
            fd, tmppath = tempfile.mkstemp(prefix="ytmp3_cookies_", suffix=".txt")
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(cookies_content)
        except OSError:
            return jsonify({"error": "No se pudo guardar cookies.txt."}), 500
        temp_cookies = tmppath
        cookies_file = tmppath

    dmin, dmax = dur_range_secs(payload.get("dmin"), payload.get("dmax"))
    clean_items = []
    for it in items:
        vid = str((it or {}).get("id") or "").strip()
        # IDs de video: 11 caracteres, alfabeto seguro
        if re.fullmatch(r"[A-Za-z0-9_-]{6,20}", vid):
            num = (it or {}).get("index", (it or {}).get("num"))
            try:
                num = int(num) if num is not None else None
            except (TypeError, ValueError):
                num = None
            try:
                dur = float((it or {}).get("duration"))
            except (TypeError, ValueError):
                dur = None
            t_start, t_end = normalize_trim({"trim_start": (it or {}).get("trim_start"),
                                             "trim_end": (it or {}).get("trim_end"),
                                             "duration": dur})
            clean_items.append({"id": vid, "title": str(it.get("title") or vid), "num": num,
                                "force": bool((it or {}).get("force")), "duration": dur,
                                "uploader": str((it or {}).get("uploader") or ""),
                                "trim_start": t_start, "trim_end": t_end})
    if not clean_items:
        return jsonify({"error": "No hay canciones seleccionadas."}), 400
    # Sin número original (p. ej. reintento antiguo): numerar en orden
    for pos, it in enumerate(clean_items, start=1):
        if not isinstance(it.get("num"), int):
            it["num"] = pos

    job = new_job(sanitize_filename(playlist_title), base_dir or str(DEFAULT_DOWNLOAD_DIR), len(clean_items))
    job["items"] = [dict(it) for it in clean_items]
    job["quality"] = quality
    job["opts"] = opts
    job["dmin"] = dmin
    job["dmax"] = dmax
    job["base_dir"] = base_dir or str(DEFAULT_DOWNLOAD_DIR)
    job["cookies_file"] = cookies_file
    job["temp_cookies"] = temp_cookies
    threading.Thread(
        target=download_job,
        args=(job, clean_items, quality, base_dir, cookies_file),
        daemon=True,
    ).start()
    return jsonify({"job_id": job["id"]})


@app.post("/api/jobs/<jid>/retry")
def api_retry(jid):
    with JOBS_LOCK:
        job = JOBS.get(jid)
    if not job:
        return jsonify({"error": "Job no encontrado."}), 404
    if job.get("status") == "descargando":
        return jsonify({"error": "El trabajo aún está en curso; cancélalo antes de reintentar."}), 409
    failed_ids = {str(r.get("id")) for r in (job.get("results") or []) if r.get("status") == "error"}
    if not failed_ids:
        return jsonify({"error": "No hay errores para reintentar."}), 400
    orig_items = job.get("items") or []
    by_id = {str(it.get("id")): it for it in orig_items if it.get("id")}
    if by_id:
        retry_items = [dict(by_id[fid]) for fid in failed_ids if fid in by_id]
        # Mantener orden original de la playlist
        retry_items.sort(key=lambda it: (it.get("num") if isinstance(it.get("num"), int) else 9999))
    else:
        # Jobs antiguos sin items guardados: reconstruir desde results
        retry_items = [
            {"id": str(r.get("id")), "title": str(r.get("title") or r.get("id")), "num": None}
            for r in (job.get("results") or []) if r.get("status") == "error"
        ]
        for pos, it in enumerate(retry_items, start=1):
            it["num"] = pos
    if not retry_items:
        return jsonify({"error": "No se pudieron reconstruir los errores."}), 500
    # Reintentar es una orden manual: pasa por encima de los criterios automáticos
    for it in retry_items:
        it["force"] = True
    base_dir = job.get("base_dir") or job.get("out_dir") or str(DEFAULT_DOWNLOAD_DIR)
    # base_dir puede ser la carpeta final ya resuelta; subir un nivel si parece serlo
    quality = job.get("quality") or "320K"
    cookies_file = job.get("cookies_file")
    # Si base_dir apunta a la subcarpeta final, usar su padre como base
    try:
        if Path(str(base_dir)).name == sanitize_filename(job.get("title", ""), "Playlist"):
            base_dir = str(Path(str(base_dir)).parent)
    except Exception:
        pass
    new = new_job(job.get("title") or "Playlist", base_dir, len(retry_items))
    new["items"] = [dict(it) for it in retry_items]
    new["quality"] = quality
    new["opts"] = dict(job.get("opts") or {})
    new["dmin"] = job.get("dmin", DUR_MIN_DEFAULT)
    new["dmax"] = job.get("dmax", DUR_MAX_DEFAULT)
    new["base_dir"] = base_dir
    new["cookies_file"] = cookies_file
    log_job(new, f"Reintento manual de {len(retry_items)} error(es) del trabajo {job.get('id')}")
    threading.Thread(
        target=download_job,
        args=(new, retry_items, quality, base_dir, cookies_file),
        daemon=True,
    ).start()
    return jsonify({"job_id": new["id"], "count": len(retry_items)})


@app.get("/api/jobs")
def api_jobs():
    purge_jobs()
    with JOBS_LOCK:
        jobs = sorted(JOBS.values(), key=lambda j: j["created"], reverse=True)
    return jsonify({"jobs": [job_public(j) for j in jobs]})


@app.delete("/api/jobs")
def api_jobs_clear():
    with JOBS_LOCK:
        finished = [jid for jid, j in JOBS.items() if j.get("status") != "descargando"]
        for jid in finished:
            JOBS.pop(jid, None)
    return jsonify({"ok": True, "removed": len(finished)})


@app.get("/api/jobs/<jid>")
def api_job(jid):
    with JOBS_LOCK:
        job = JOBS.get(jid)
    if not job:
        return jsonify({"error": "Job no encontrado."}), 404
    return jsonify(job_public(job))


@app.post("/api/jobs/<jid>/cancel")
def api_cancel(jid):
    with JOBS_LOCK:
        job = JOBS.get(jid)
    if not job:
        return jsonify({"error": "Job no encontrado."}), 404
    job["cancel"].set()
    try:
        with job["lock"]:
            procs = list(job.get("procs") or [])
            if job.get("proc") is not None:
                procs.append(job["proc"])
    except Exception:
        procs = []
    for proc in procs:
        kill_proc_tree(proc)
    return jsonify({"ok": True})


@app.post("/api/open-folder")
def api_open_folder():
    data = request.get_json(silent=True) or {}
    path = str(data.get("path") or "").strip()
    p = Path(path).expanduser() if path else DEFAULT_DOWNLOAD_DIR
    if p.is_dir():
        if sys.platform.startswith("win"):
            os.startfile(str(p))  # noqa: S606 - app personal local
            return jsonify({"ok": True})
        return jsonify({"ok": True, "note": "Abre la carpeta manualmente: %s" % p})
    return jsonify({"error": "La carpeta no existe todavía."}), 404


def clean_stale_cookies() -> None:
    """Borra cookies temporales de ejecuciones anteriores (p. ej. si se mató el proceso)."""
    try:
        tmp = Path(tempfile.gettempdir())
        for p in tmp.glob("ytmp3_cookies_*.txt"):
            try:
                if time.time() - p.stat().st_mtime > 3600:
                    p.unlink()
            except OSError:
                pass
    except Exception:
        pass


if __name__ == "__main__":
    clean_stale_cookies()
    port = int(os.environ.get("PORT", "5088"))
    if maybe_self_update():
        print("Reiniciando con la versión nueva...")
        os.environ["YTMP3_UPDATED"] = "1"
        os.execv(sys.executable, [sys.executable, str(Path(__file__).resolve())])
    print(f"YTMusic-MP3 v{APP_VERSION} - http://127.0.0.1:{port}")
    # Solo local. No cambiar a 0.0.0.0.
    app.run(host="127.0.0.1", port=port, debug=False, threaded=True)

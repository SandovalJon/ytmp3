@echo off
rem YTMusic-MP3 - Instalador y lanzador local (doble clic y listo)
cd /d "%~dp0"
title YTMusic - MP3

echo ============================================
echo   YTMusic - MP3
echo ============================================
echo.

rem --- 1. Buscar Python ---
set "PYCMD="
where py >nul 2>nul && set "PYCMD=py -3"
if not defined PYCMD where python >nul 2>nul && set "PYCMD=python"
if not defined PYCMD (
  echo No se encontro Python en este equipo.
  echo.
  echo Instala Python 3.11 o mas nuevo desde https://www.python.org/downloads/
  echo IMPORTANTE: en el instalador marca la casilla "Add python.exe to PATH".
  echo Cuando termine la instalacion, vuelve a hacer doble clic en este archivo.
  echo.
  start "" https://www.python.org/downloads/
  pause
  exit /b 1
)

rem --- 2. Primera vez: crear el entorno e instalar dependencias ---
if not exist ".venv\Scripts\python.exe" (
  echo Primera vez: creando el entorno e instalando las dependencias.
  echo Esto tarda unos minutos y solo pasa una vez. No cierres esta ventana.
  echo.
  %PYCMD% -m venv .venv
  if errorlevel 1 (
    echo.
    echo No se pudo crear el entorno virtual.
    echo Revisa que Python este bien instalado y vuelve a intentarlo.
    pause
    exit /b 1
  )
  ".venv\Scripts\python.exe" -m pip install --upgrade pip
  ".venv\Scripts\python.exe" -m pip install -r requirements.txt
  if errorlevel 1 (
    echo.
    echo No se pudieron instalar las dependencias.
    echo Revisa tu conexion a internet y vuelve a hacer doble clic para reintentar.
    pause
    exit /b 1
  )
  echo.
  echo Instalacion lista.
) else (
  rem --- 3. Comprobar que las dependencias responden; si no, reparar ---
  ".venv\Scripts\python.exe" -c "import flask, yt_dlp, imageio_ffmpeg" 2>nul
  if errorlevel 1 (
    echo Reparando las dependencias...
    ".venv\Scripts\python.exe" -m pip install -r requirements.txt
  )
)

rem --- 4. Abrir el navegador y arrancar la app ---
echo.
echo Iniciando YTMusic - MP3 en http://127.0.0.1:5088 ...
echo (Deja esta ventana abierta; cierrala para detener la app)
start "" /min cmd /c "timeout /t 3 /nobreak >nul & start http://127.0.0.1:5088"
".venv\Scripts\python.exe" app.py
echo.
echo La app se detuvo. Si arriba ves un error, hazle una captura.
pause

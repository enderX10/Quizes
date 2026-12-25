@echo off
rem Builds Quizes.exe, one file that works on other Windows computers without Python.
rem Needs venv-win (see README.txt). Close Quizes.exe before building.
cd /d "%~dp0"
if not defined PYTHON set "PYTHON=venv-win\Scripts\python.exe"
if not defined BUILD set "BUILD=%TEMP%\quizes_build"
"%PYTHON%" -m pip install -q --disable-pip-version-check pyinstaller || exit /b 1
"%PYTHON%" -c "import os; from PIL import Image; os.makedirs(r'%BUILD%', exist_ok=True); Image.open('static/icon-180.png').save(r'%BUILD%\icon.ico', sizes=[(n, n) for n in (16, 32, 48, 128)])" || exit /b 1
"%PYTHON%" -m PyInstaller --noconfirm --clean --onefile --windowed --name Quizes --icon "%BUILD%\icon.ico" ^
  --distpath . --workpath "%BUILD%" --specpath "%BUILD%" ^
  --add-data "%CD%\templates;templates" --add-data "%CD%\static;static" --add-data "%CD%\languages;languages" ^
  --add-data "%CD%\generator.html;." --add-data "%CD%\language_generator.html;." --add-data "%CD%\hotspot.ps1;." ^
  --hidden-import app --hidden-import engineio.async_drivers.eventlet --hidden-import PIL.ImageTk ^
  --collect-submodules eventlet --collect-submodules dns ^
  quizes_desktop.py || exit /b 1
echo.
echo Done: %CD%\Quizes.exe

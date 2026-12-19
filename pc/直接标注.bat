@echo off
cd /d "%~dp0"
python label_gui.py --data "<workspace>\skyai_dataset"
echo.
pause

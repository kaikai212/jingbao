@echo off
cd /d "%~dp0"
if not "%~1"=="" goto run_arg
echo.
echo  ============================================
echo    光遇数据集标注器
echo    请把数据文件夹（含 images 的那个）拖进这个窗口，
echo    然后按回车键开始标注。
echo  ============================================
echo.
set /p D=数据集路径：
if "%D%"=="" goto end
set "D=%D:"=%"
goto run
:run_arg
set "D=%~1"
:run
python label_gui.py --data "%D%"
:end
echo.
pause

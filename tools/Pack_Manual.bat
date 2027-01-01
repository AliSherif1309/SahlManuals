@echo off
setlocal EnableExtensions
title Sahl Manuals Packer

if not "%~1"=="" (
    python "%~dp0pack_manuals.py" %*
) else (
    echo ==========================================
    echo   Sahl Manuals Packer (Folder or .ZIP)
    echo ==========================================
    echo.
    set /p "INPUT_PATH=Drag a Service Center folder or .zip here and press Enter: "
    if not defined INPUT_PATH (
        echo No path entered. Exiting.
        pause
        exit /b 1
    )
    python "%~dp0pack_manuals.py" "%INPUT_PATH%"
)

echo.
pause

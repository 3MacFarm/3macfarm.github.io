@echo off
title 3MacFarm - Desktop shortcut
set "APPDIR=%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -Command "$d=$env:APPDIR; $w=New-Object -ComObject WScript.Shell; $s=$w.CreateShortcut([Environment]::GetFolderPath('Desktop')+'\3MacFarm.lnk'); $s.TargetPath=$d+'index.html'; $s.WorkingDirectory=$d; $s.IconLocation=$d+'icon.ico'; $s.Description='Cowshed - 3MacFarm'; $s.Save()"
echo.
echo Shortcut "3MacFarm" created on the Desktop.
pause

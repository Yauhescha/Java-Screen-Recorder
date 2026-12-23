@echo off
setlocal
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\prepare-ffmpeg.ps1"
if errorlevel 1 exit /b 1
call mvn clean package
if errorlevel 1 exit /b 1
for /f "delims=" %%V in ('powershell -NoProfile -Command "([xml](Get-Content pom.xml)).project.version"') do set "APP_VERSION=%%V"
java --enable-native-access=ALL-UNNAMED -jar "target\java-screen-recorder-%APP_VERSION%-all.jar"

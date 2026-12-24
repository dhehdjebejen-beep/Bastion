@echo off
cd /d "%~dp0"
call "%~dp0gradlew.bat" %* > "%~dp0build.log" 2>&1
exit /b %ERRORLEVEL%

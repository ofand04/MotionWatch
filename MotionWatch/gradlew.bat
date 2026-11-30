@echo off
setlocal
set VERSION=8.13
set BASE=%USERPROFILE%\.gradle\motionwatch
set DIST=%BASE%\gradle-%VERSION%
if not exist "%DIST%\bin\gradle.bat" (
  echo Gradle %VERSION% is not installed in %BASE%.
  echo Run gradlew from a Unix-like shell with curl and unzip, or install Gradle %VERSION% manually.
  exit /b 1
)
call "%DIST%\bin\gradle.bat" %*

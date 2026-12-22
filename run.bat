@echo off
setlocal
rem Compile the Java server and start it from the project root.
cd /d "%~dp0"
if not exist build mkdir build
javac -encoding UTF-8 -d build HrAttendanceServer.java
if errorlevel 1 exit /b 1
java -cp build HrAttendanceServer

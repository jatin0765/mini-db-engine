@echo off
REM Starts the Java backend so ../web (the frontend) can drive the real engine in "Java engine" mode.
REM Then open ..\web\index.html with Live Server and switch its Engine dropdown to "Java engine".
REM Needs a JDK 17+ (javac) on the PATH.
cd /d "%~dp0.."
if exist out rmdir /s /q out
mkdir out
javac -d out -sourcepath src\main\java src\main\java\com\jatinprakash\minidb\Main.java src\main\java\com\jatinprakash\minidb\crashtest\CrashWorker.java src\main\java\com\jatinprakash\minidb\web\ApiServer.java
if errorlevel 1 (
  echo Compilation failed. Is a JDK installed ^(javac on the PATH^)?
  exit /b 1
)
java -cp out com.jatinprakash.minidb.web.ApiServer %*

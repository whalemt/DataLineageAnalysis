@echo off
setlocal
cd /d %~dp0
if not defined JAVA_HOME (
  echo 请先设置 JAVA_HOME
  exit /b 1
)
if not exist out\classes mkdir out\classes
if not exist dist mkdir dist
echo [1/3] compile
dir /s /b src\main\java\*.java > out\sources.txt
"%JAVA_HOME%\bin\javac" --release 8 -encoding UTF-8 -cp lib\javax.servlet-api-3.1.0.jar -d out\classes @out\sources.txt || exit /b 1
if exist build\webapp rmdir /s /q build\webapp
mkdir build\webapp\WEB-INF\classes
xcopy /e /i /q src\main\webapp build\webapp >nul
xcopy /e /i /q out\classes build\webapp\WEB-INF\classes >nul
echo [2/3] package
pushd build\webapp
"%JAVA_HOME%\bin\jar" cf ..\..\dist\db2look-lineage.war .
popd
echo [3/3] done: dist\db2look-lineage.war

@echo off
setlocal
cd /d %~dp0
rem 版本号与 build.sh 保持一致：改版时两处同步改
set VERSION=v2026-12-23b · 第三批解析
set VERSION_PARAM=20261223b
if not defined JAVA_HOME (
  echo 请先设置 JAVA_HOME
  exit /b 1
)
if not exist out\classes mkdir out\classes
if not exist out\jakarta mkdir out\jakarta
if not exist dist mkdir dist

echo [1/4] compile javax (Tomcat 8.5/9)
dir /s /b src\main\java\*.java > out\sources.txt
"%JAVA_HOME%\bin\javac" --release 8 -encoding UTF-8 -cp lib\javax.servlet-api-3.1.0.jar -d out\classes @out\sources.txt || exit /b 1
if exist build\webapp rmdir /s /q build\webapp
mkdir build\webapp\WEB-INF\classes
xcopy /e /i /q src\main\webapp build\webapp >nul
powershell -NoProfile -Command "$p='build\webapp\index.html'; $c=Get-Content -Raw -Encoding UTF8 $p; $c=$c -replace '(<div class=\"version-chip\"[^>]*>)[^<]*(</div>)', '$1%VERSION%$2' -replace '\?v=[0-9a-zA-Z]*', '?v=%VERSION_PARAM%'; [IO.File]::WriteAllText((Resolve-Path $p), $c, (New-Object Text.UTF8Encoding $false))" || exit /b 1
powershell -NoProfile -Command "if (-not (Select-String -Path build\webapp\index.html -SimpleMatch '%VERSION%' -Quiet)) { exit 1 }" || (
  echo 错误：javax 包版本号注入失败
  exit /b 1
)
xcopy /e /i /q out\classes build\webapp\WEB-INF\classes >nul
pushd build\webapp
"%JAVA_HOME%\bin\jar" cf ..\..\dist\db2look-lineage.war .
popd

echo [2/4] compile jakarta (Tomcat 10+)
if exist build\jakarta-src rmdir /s /q build\jakarta-src
if exist build\jakarta-webapp rmdir /s /q build\jakarta-webapp
mkdir build\jakarta-src
mkdir build\jakarta-webapp\WEB-INF\classes
xcopy /e /i /q src\main\java build\jakarta-src >nul
powershell -NoProfile -Command "Get-ChildItem -Recurse -Filter *.java build\jakarta-src | ForEach-Object { (Get-Content -Raw -Encoding UTF8 $_.FullName) -replace 'javax\.servlet','jakarta.servlet' | Set-Content -Encoding UTF8 $_.FullName }" || exit /b 1
powershell -NoProfile -Command "if (Select-String -Recurse -Pattern 'javax\.servlet' build\jakarta-src\*.java -Quiet) { exit 1 }" || (
  echo 错误：jakarta 源码仍残留 javax.servlet 引用
  exit /b 1
)
dir /s /b build\jakarta-src\*.java > out\jakarta-sources.txt
"%JAVA_HOME%\bin\javac" --release 11 -encoding UTF-8 -cp lib\jakarta.servlet-api-6.0.0.jar -d out\jakarta @out\jakarta-sources.txt || exit /b 1
xcopy /e /i /q src\main\webapp build\jakarta-webapp >nul
powershell -NoProfile -Command "$p='build\jakarta-webapp\index.html'; $c=Get-Content -Raw -Encoding UTF8 $p; $c=$c -replace '(<div class=\"version-chip\"[^>]*>)[^<]*(</div>)', '$1%VERSION%$2' -replace '\?v=[0-9a-zA-Z]*', '?v=%VERSION_PARAM%'; [IO.File]::WriteAllText((Resolve-Path $p), $c, (New-Object Text.UTF8Encoding $false))" || exit /b 1
powershell -NoProfile -Command "if (-not (Select-String -Path build\jakarta-webapp\index.html -SimpleMatch '%VERSION%' -Quiet)) { exit 1 }" || (
  echo 错误：jakarta 包版本号注入失败
  exit /b 1
)
xcopy /e /i /q out\jakarta build\jakarta-webapp\WEB-INF\classes >nul
powershell -NoProfile -Command "(Get-Content -Raw -Encoding UTF8 src\main\webapp\WEB-INF\web.xml) -replace 'http://xmlns.jcp.org/xml/ns/javaee http://xmlns.jcp.org/xml/ns/javaee/web-app_3_1.xsd','https://jakarta.ee/xml/ns/jakartaee https://jakarta.ee/xml/ns/jakartaee/web-app_5_0.xsd' -replace 'xmlns=\"http://xmlns.jcp.org/xml/ns/javaee\"','xmlns=\"https://jakarta.ee/xml/ns/jakartaee\"' -replace 'version=\"3.1\"','version=\"5.0\"' | Set-Content -Encoding UTF8 build\jakarta-webapp\WEB-INF\web.xml" || exit /b 1
findstr /c:"jakarta.ee/xml/ns/jakartaee" build\jakarta-webapp\WEB-INF\web.xml >nul || (
  echo 错误：jakarta 包 web.xml 命名空间转换失败
  exit /b 1
)
pushd build\jakarta-webapp
"%JAVA_HOME%\bin\jar" cf ..\..\dist\db2look-lineage-tomcat10.war .
popd

echo [3/4] done
echo   dist\db2look-lineage.war
echo   dist\db2look-lineage-tomcat10.war
echo [4/4] finished

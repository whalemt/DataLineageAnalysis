#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
mkdir -p out/classes out/jakarta dist
echo "[1/4] 编译 javax (Tomcat 8.5/9)"
javac --release 8 -encoding UTF-8 -cp lib/javax.servlet-api-3.1.0.jar \
  -d out/classes $(find src/main/java -name '*.java')
rm -rf build/webapp && mkdir -p build/webapp/WEB-INF/classes
cp -r src/main/webapp/* build/webapp/
cp -r out/classes/* build/webapp/WEB-INF/classes/
(cd build/webapp && jar cf ../../dist/db2look-lineage.war .)

echo "[2/4] 编译 jakarta (Tomcat 10+)"
rm -rf build/jakarta-src build/jakarta-webapp
mkdir -p build/jakarta-src build/jakarta-webapp/WEB-INF/classes
cp -r src/main/java/* build/jakarta-src/
sed -i 's/javax\.servlet/jakarta.servlet/g' build/jakarta-src/com/lineage/ApiServlet.java
javac --release 11 -encoding UTF-8 -cp lib/jakarta.servlet-api-6.0.0.jar \
  -d out/jakarta $(find build/jakarta-src -name '*.java')
cp -r src/main/webapp/* build/jakarta-webapp/
cp -r out/jakarta/* build/jakarta-webapp/WEB-INF/classes/
sed 's#http://xmlns.jcp.org/xml/ns/javaee http://xmlns.jcp.org/xml/ns/javaee/web-app_3_1.xsd#https://jakarta.ee/xml/ns/jakartaee https://jakarta.ee/xml/ns/jakartaee/web-app_5_0.xsd#; s#xmlns="http://xmlns.jcp.org/xml/ns/javaee"#xmlns="https://jakarta.ee/xml/ns/jakartaee"#; s#version="3.1"#version="5.0"#' \
  src/main/webapp/WEB-INF/web.xml > build/jakarta-webapp/WEB-INF/web.xml
(cd build/jakarta-webapp && jar cf ../../dist/db2look-lineage-tomcat10.war .)

echo "[3/4] 打包源码"
rm -f dist/db2look-lineage-src.zip
zip -qr dist/db2look-lineage-src.zip src lib test README.md build.sh build.bat pom.xml docs

echo "[4/4] 完成"
ls -lh dist/*.war

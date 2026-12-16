#!/usr/bin/env bash
# 零依赖回归测试：编译主代码（javax 线）+ 断言式测试并运行。
# 用法：在 源码/ 目录下执行 bash test/run-tests.sh
set -e
cd "$(dirname "$0")/.."
mkdir -p out/classes out/test-classes
javac --release 8 -encoding UTF-8 -cp lib/javax.servlet-api-3.1.0.jar \
  -d out/classes $(find src/main/java -name '*.java')
javac --release 8 -encoding UTF-8 -cp out/classes:lib/javax.servlet-api-3.1.0.jar \
  -d out/test-classes test/TestMain.java
java -cp out/classes:out/test-classes:lib/javax.servlet-api-3.1.0.jar TestMain ../sample.db2look.sql

#!/bin/sh
# Builds ModSync with plain javac. Needs fabric-loader, gson and slf4j-api jars in $LIBS.
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir out
javac --release 21 -cp "$LIBS/fabric-loader-0.20.1.jar:$LIBS/gson-2.13.1.jar:$LIBS/slf4j-api-2.0.17.jar" -d out src/main/java/com/modsync/ModSync.java
cp src/main/resources/fabric.mod.json out/
(cd out && jar cf ../ModSync-Fabric-1.0.0.jar .)

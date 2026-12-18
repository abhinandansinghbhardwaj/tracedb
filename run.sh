#!/usr/bin/env bash
set -e

mkdir -p out
echo "Compiling TraceDB..."
find src -name "*.java" > sources.txt
javac -d out @sources.txt
rm -f sources.txt

MODE="${1:---web}"
echo "Starting TraceDB ($MODE)..."
java -cp out com.tracedb.Main "$MODE" "${@:2}"

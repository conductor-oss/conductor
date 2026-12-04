#!/bin/sh
# Build ui-next and copy assets into the server resource directories.
set -e

cd ui-next
pwd
pnpm install
pnpm build
echo "Done building ui-next, copying dist to server"
cd ..
pwd
mkdir -p server/src/main/resources/static
rm -rf server/src/main/resources/static/*
cp -r ui-next/dist/. server/src/main/resources/static/

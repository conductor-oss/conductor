#!/bin/sh
# Build the ui-next bundle. The server jar embeds ui-next/dist directly at build
# time (see server/build.gradle), so no copy step is needed any more - the old
# copy into server/src/main/resources/static is obsolete and that directory is
# no longer read.
set -e

cd ui-next
pnpm install
pnpm build
echo "Done building ui-next; server builds will embed ui-next/dist from here."

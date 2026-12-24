#!/bin/bash
# 作業用のコピーを、プロジェクトの共有フォルダへ写す。変更の履歴も dist/dbmcp.bundle に残す（git clone dbmcp.bundle で取り出せる）。
set -eu
cd "$(dirname "$0")/.."
T=${1:-/mnt/project-files/dbmcp/}
mkdir -p "$T"
git ls-files -z | tar --null -T - -cf - | tar -C "$T" -xf -
bundle=$(mktemp)
trap 'rm -f "$bundle"' EXIT
git bundle create -q "$bundle" HEAD master
mkdir -p "$T/dist"
cp "$bundle" "$T/dist/dbmcp.bundle"

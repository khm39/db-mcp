#!/bin/bash
# 作業用のコピーを、プロジェクトの共有フォルダへ写す。
set -eu
cd "$(dirname "$0")/.."
T=${1:-/mnt/project-files/dbmcp/}
mkdir -p "$T"
git ls-files -z | tar --null -T - -cf - | tar -C "$T" -xf -

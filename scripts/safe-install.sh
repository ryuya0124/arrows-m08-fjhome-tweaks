#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
if [[ ${1:-} == adb ]]; then shift; fi
if [[ ${1:-} != -s || -z ${2:-} || $# -gt 3 ]]; then
    echo "使い方: $0 -s <serial> [APK]" >&2
    exit 2
fi
serial=$2
apk=${3:-"$root/app/build/outputs/apk/release/app-release.apk"}
[[ -f "$apk" ]] || { echo "APK が見つかりません: $apk" >&2; exit 2; }
# 端末へファイルを書き出さず、検査完了後にのみ導入する。
if ! result=$(adb -s "$serial" shell -T 'su -c sh' < "$root/app/src/main/assets/vector-fd-check.sh"); then
    echo "${result:-UNKNOWN 権限または端末接続を確認してください}。導入を中止します。" >&2
    exit 1
fi
if [[ $result == CONTAMINATED\ * ]]; then
    echo "CONTAMINATED 保持 FD が Vector ラッパーと一致します。導入を中止します。端末を完全再起動してください。" >&2
    exit 1
fi
if ! [[ $result =~ ^HEALTHY\ [0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\ [1-9][0-9]*\ [1-9][0-9]*\ [0-9]+\ [0-9]+\ [0-9]+:[0-9]+$ ]]; then
    echo "UNKNOWN 健全性を確認できないため導入を中止します。$result" >&2
    exit 1
fi
exec adb -s "$serial" install -r "$apk"

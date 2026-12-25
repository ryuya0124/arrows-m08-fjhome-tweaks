#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
usage() {
    echo "使い方: $0 [--deep] -s <serial> [APK]" >&2
    exit 2
}

deep=false
if [[ ${1:-} == adb ]]; then shift; fi
if [[ ${1:-} == --deep ]]; then deep=true; shift; fi
[[ ${1:-} == -s && -n ${2:-} ]] || usage
serial=$2
shift 2
if [[ ${1:-} == --deep ]]; then deep=true; shift; fi
[[ $# -le 1 ]] || usage
apk=${1:-"$root/app/build/outputs/apk/release/app-release.apk"}
[[ -f "$apk" ]] || { echo "APK が見つかりません: $apk" >&2; exit 2; }

# 欠けた値を区別できるように区切りを残し、数値の桁あふれや八進数解釈を避ける。
restarted=false
initial_count=
initial_elapsed=
check_generation() {
    if [[ $1 =~ ^[0-9]+$ && ! $1 =~ ^0*[0-2]$ ]] ||
       [[ $2 =~ ^[0-9]+$ && ! $2 =~ ^0*([0-9]{1,5}|[12][0-9]{5})$ ]]; then
        restarted=true
    fi
    [[ $1 =~ ^[0-9]+$ && $2 =~ ^[0-9]+$ && $restarted == false ]] || return 1
    if [[ -z $initial_count ]]; then
        initial_count=$1
        initial_elapsed=$2
    elif [[ $1 != "$initial_count" || $2 != "$initial_elapsed" ]]; then
        restarted=true
        return 1
    fi
    return 0
}

startup=$(adb -s "$serial" shell 'echo "$(getprop sys.system_server.start_count) $(getprop sys.system_server.start_elapsed)"') || startup=
startup=${startup%$'\r'}
if [[ $startup =~ ^([^[:space:]]*)\ ([^[:space:]]*)$ ]] &&
   check_generation "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}" && [[ $deep == false ]]; then
    exec adb -s "$serial" install -r "$apk"
fi

# 明示指定時と起動情報に異常がある場合だけ、端末へファイルを書き出さずに FD を検査する。
verified=false
if result=$(adb -s "$serial" shell -T 'su -c sh' < "$root/app/src/main/assets/vector-fd-check.sh"); then
    if [[ $result =~ ^HEALTHY\ [0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\ [1-9][0-9]*\ [1-9][0-9]*\ ([0-9]+)\ ([0-9]+)\ [0-9]+:[0-9]+$ ]]; then
        # 最初の取得失敗や検査開始までのソフト再起動も見逃さない。
        verified=true
        check_generation "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}" || restarted=true
    fi
fi
if [[ $result == CONTAMINATED\ * ]]; then
    echo "CONTAMINATED 保持 FD が Vector ラッパーと一致します。導入を中止します。端末を完全再起動してください。" >&2
elif [[ $verified == false ]]; then
    echo "UNKNOWN 健全性を確認できないため導入を中止します。${result:-権限または端末接続を確認してください}" >&2
fi
if [[ $restarted == true ]]; then
    echo "ソフト再起動を検知したため導入を中止します。端末を完全再起動してください。" >&2
    exit 1
fi
[[ $verified == true ]] || exit 1
exec adb -s "$serial" install -r "$apk"

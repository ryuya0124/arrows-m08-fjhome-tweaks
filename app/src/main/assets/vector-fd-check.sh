#!/system/bin/sh
# 管理画面と導入ツールで同じ検査を行う。通常の APEX パスは上書き済みのため比較に使わない。
unknown() {
    echo "UNKNOWN $1"
    exit 1
}

generation() {
    daemon=$(pidof vectord) || return 1
    case "$daemon" in ''|*[!0-9]*) return 1 ;; esac
    line=$(cat "/proc/$daemon/stat") || return 1
    # プロセス名の空白と括弧を除き、第 22 フィールドの起動時刻まで進める。
    set -- ${line##*) }
    shift 19 || return 1
    ticks=$1
    boot=$(cat /proc/sys/kernel/random/boot_id) || return 1
    count=$(getprop sys.system_server.start_count) || return 1
    elapsed=$(getprop sys.system_server.start_elapsed) || return 1
    for number in "$ticks" "$count" "$elapsed"; do
        case "$number" in ''|*[!0-9]*) return 1 ;; esac
    done
    case "$boot" in ????????-????-????-????-????????????) ;; *) return 1 ;; esac
    echo "$boot $daemon $ticks $count $elapsed"
}

fingerprint() {
    metadata=$(stat -Lc '%d:%i:%s' "$1") || return 1
    case "$metadata" in ''|*[!0-9:]*|*:*:0) return 1 ;; esac
    digest=$(sha256sum "$1") || return 1
    digest=${digest%% *}
    case "$digest" in *[!a-f0-9]*) return 1 ;; esac
    [ "${#digest}" -eq 64 ] && [ "$metadata" = "$(stat -Lc '%d:%i:%s' "$1")" ] || return 1
    echo "$metadata:$digest"
}

descriptors() {
    for entry in /proc/"$pid"/fd/[0-9]*; do
        link=$(readlink "$entry") || return 1
        case "$link" in
            */dex2oat64) ;;
            */dex2oat64' (deleted)') return 1 ;;
            *) continue ;;
        esac
        number=${entry##*/}
        mount=$(sed -n 's/^mnt_id:[[:space:]]*//p' "/proc/$pid/fdinfo/$number") || return 1
        case "$mount" in ''|*[!0-9]*) return 1 ;; esac
        value=$(fingerprint "$entry") || return 1
        echo "$number:$mount:$value"
    done
}

[ "$(id -u)" = 0 ] || unknown 'root 権限がありません'
before=$(generation) || unknown 'vectord または起動情報を取得できません'
set -- $before
pid=$2
start_count=$4
start_elapsed=$5
wrapper=/data/adb/modules/zygisk_vector/bin/dex2oat64
wrapped=$(fingerprint "$wrapper") || unknown 'Vector ラッパーを検査できません'
records=$(descriptors) || unknown 'FD またはマウント情報を取得できません'
[ -n "$records" ] || unknown 'dex2oat64 の保持 FD がありません'
state=HEALTHY
for record in $records; do
    value=${record#*:*:}
    if [ "$value" = "$wrapped" ]; then
        state=CONTAMINATED
        break
    fi
    # 同じ inode で内容が異なる場合や、別 inode にあるラッパーのコピーも許可しない。
    stock=false
    if [ "${value%:*:*}" != "${wrapped%:*:*}" ] && [ "${value##*:}" != "${wrapped##*:}" ]; then
        for art in /apex/com.android.art@*/bin/dex2oat64; do
            [ -f "$art" ] || continue
            original=$(fingerprint "$art") || continue
            if [ "$original" = "$value" ]; then
                stock=true
                break
            fi
        done
    fi
    [ "$stock" = true ] || state=UNKNOWN
done
again=$(descriptors) || unknown 'FD 再検査に失敗しました'
[ "$again" = "$records" ] || unknown '検査中に FD が変化しました'
[ "$(fingerprint "$wrapper")" = "$wrapped" ] || unknown '検査中にラッパーが変化しました'
after=$(generation) || unknown '起動情報を再取得できません'
set -- $after
[ "$4" = "$start_count" ] && [ "$5" = "$start_elapsed" ] || unknown '検査中に system_server が再起動しました'
[ "$before" = "$after" ] || unknown '検査中に起動世代が変化しました'
[ "$state" != UNKNOWN ] || unknown '保持 FD が純正 ART と一致しません'
# 診断用に先頭の FD 番号とマウント番号を添える。
set -- $records
echo "$state $before ${1%:*:*:*:*}"

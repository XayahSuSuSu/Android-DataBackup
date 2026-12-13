#!/system/bin/sh

guard_load_locale() {
    local dir="$1/locales" tag line
    tag=$(getprop persist.sys.locale)
    [ -n "$tag" ] || tag=$(getprop ro.product.locale)
    tag=$(printf '%s' "${tag%%,*}" | tr 'A-Z_' 'a-z-')
    case "$tag" in
        ''|*[!a-z0-9-]*) tag=en ;;
        in|in-*) tag=id${tag#in} ;;
        iw|iw-*) tag=he${tag#iw} ;;
        ji|ji-*) tag=yi${tag#ji} ;;
    esac
    # Prefer an exact translation. Map Chinese script variants to their regional resources.
    if [ ! -f "$dir/$tag.conf" ]; then
        case "$tag" in
            zh-hans|zh-hans-*) tag=zh-cn ;;
            zh-hk*|zh-mo*|zh-hant-hk*|zh-hant-mo*) tag=zh-hk ;;
            zh-tw*|zh-hant*) tag=zh-tw ;;
            zh|zh-*) tag=zh-cn ;;
        esac
    fi
    while [ ! -f "$dir/$tag.conf" ] && [ "${tag%-*}" != "$tag" ]; do
        tag=${tag%-*}
    done
    [ -f "$dir/$tag.conf" ] || tag=en

    # Translations are data. Keep shell syntax and embedded '=' characters literal.
    while IFS= read -r line; do
        case "$line" in
            name=*) guard_name=${line#*=} ;;
            description=*) guard_description=${line#*=} ;;
            unsupported_android=*) guard_unsupported_android=${line#*=} ;;
            unsupported_arch=*) guard_unsupported_arch=${line#*=} ;;
            missing_libraries=*) guard_missing_libraries=${line#*=} ;;
            update_failed=*) guard_update_failed=${line#*=} ;;
            enable_zygisk=*) guard_enable_zygisk=${line#*=} ;;
            session_locks=*) guard_session_locks=${line#*=} ;;
        esac
    done < "$dir/$tag.conf"
    [ -n "${guard_name:-}" ] && [ -n "${guard_description:-}" ]
}

guard_write_properties() {
    local line
    while IFS= read -r line; do
        case "$line" in
            name=*) line="name=$guard_name" ;;
            description=*) line="description=$guard_description" ;;
        esac
        printf '%s\n' "$line" || return 1
    done
}

guard_update_properties() {
    local prop="$1/module.prop" tmp
    if grep -Fqx "name=$guard_name" "$prop" && grep -Fqx "description=$guard_description" "$prop"; then
        return 0
    fi

    # Keep the original file intact until both localized fields have been written.
    tmp=$(mktemp "$prop.XXXXXX") || return 1
    guard_write_properties < "$prop" > "$tmp" && chmod 0644 "$tmp" && mv -f "$tmp" "$prop" && return 0
    rm -f "$tmp"
    return 1
}

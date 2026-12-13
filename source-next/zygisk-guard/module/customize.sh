#!/system/bin/sh

. "$MODPATH/locale.sh"
guard_load_locale "$MODPATH" || abort "Cannot load module translations."
[ "$API" -ge 24 ] || abort "$guard_unsupported_android"
case "$ARCH" in
    arm|arm64|x86|x64|x86_64) ;;
    *) abort "$guard_unsupported_arch ($ARCH)" ;;
esac
[ -d "$MODPATH/zygisk" ] || abort "$guard_missing_libraries"
guard_update_properties "$MODPATH" || abort "$guard_update_failed"
ui_print "- $guard_name"
if [ "${ZYGISK_ENABLED:-}" != 1 ]; then
    ui_print "! $guard_enable_zygisk"
fi
ui_print "- $guard_session_locks"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755

#!/system/bin/sh

# Run once during late_start. A language change takes effect on the next boot.
MODDIR=$(dirname "$0")
. "$MODDIR/locale.sh"
guard_load_locale "$MODDIR" && guard_update_properties "$MODDIR"

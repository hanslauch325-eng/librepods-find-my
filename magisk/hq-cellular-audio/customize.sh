#!/system/bin/sh

ui_print "LibrePods HQ Cellular Audio permissions overlay"
if [ ! -f "$MODPATH/LibrePods.apk" ]; then
  abort "The module ZIP must contain LibrePods.apk at its root."
fi

mkdir -p "$MODPATH/system/priv-app/LibrePods"
mv "$MODPATH/LibrePods.apk" "$MODPATH/system/priv-app/LibrePods/LibrePods.apk"
chmod 0755 "$MODPATH/system/priv-app" "$MODPATH/system/priv-app/LibrePods"
chmod 0644 "$MODPATH/system/priv-app/LibrePods/LibrePods.apk"

ui_print "Installed LibrePods as a systemless privileged app."
ui_print "The privileged permission allowlist is installed under system/etc/permissions."
ui_print "RECORD_AUDIO remains user-controlled and must be granted by the user."

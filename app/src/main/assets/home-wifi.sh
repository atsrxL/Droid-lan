#!/system/bin/sh
# Only return the connected SSID. Do not forward WifiInfo or probe the router.
PATH=/system/bin:/system/xbin
cmd wifi status 2>/dev/null | grep '^Wifi is connected to '

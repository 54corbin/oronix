# Included only by pilot.sh in its own build directory.
override KEYSTORE_PROPERTIES :=
override KEYSTORE :=
override KEY_ALIAS :=
override KEYSTORE_PASS :=
override KEY_PASS :=
APK_MANIFEST = AndroidManifest.xml
override APPLICATION_ID := today.honkai.oronix.pilot
APK_LINK_FLAGS = --rename-manifest-package $(APPLICATION_ID)
APK_EXTRA_JAVA = tools/wayland-lab/PilotActivity.java

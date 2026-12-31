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
WLBRIDGE_SRCS += $(wildcard app/jni/wayland/upstream/*.c)
WL_INC += -DORONIX_WLROOTS -DWLR_USE_UNSTABLE -I../wayland-lab/include -ffunction-sections -fdata-sections
WL_LIBS = -L../wayland-lab/lib -lwlroots -lpixman-1 -lwayland-server -lffi -lm \
          -Wl,--no-undefined,--gc-sections,--exclude-libs,ALL

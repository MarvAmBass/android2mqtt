# The app has no dependencies and no reflection, so the default rules plus the
# manifest-declared components are enough. Keeping the entry points explicit
# anyway, because a silently stripped Service fails only at runtime.
-keep class io.github.marvambass.android2mqtt.MainActivity { *; }
-keep class io.github.marvambass.android2mqtt.TelemetryService { *; }
-keep class io.github.marvambass.android2mqtt.BootReceiver { *; }

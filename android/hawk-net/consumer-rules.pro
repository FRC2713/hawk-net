# Keep manifest-declared Service entry point (and subclasses) when host apps opt into HawkNetService.
# Room ships its own consumer keep rules for HawkNetDatabase and DAOs.
-keep class org.frc2713.hawknet.HawkNetService { <init>(); }
-keep class * extends org.frc2713.hawknet.HawkNetService { <init>(); }

[app]
title = Voice Launcher
package.name = vlauncherphone
package.domain = org.vlauncher
source.dir = .
source.include_exts = py,png,jpg,kv,atlas
source.exclude_dirs = java,bin,.buildozer,__pycache__
version = 1.0
requirements = python3,kivy==2.3.0
orientation = portrait
fullscreen = 0

android.permissions = INTERNET,RECORD_AUDIO,CAMERA
android.api = 34
android.ndk = 25b
android.minapi = 24
android.archs = arm64-v8a
android.accept_sdk_license = True

android.add_src = java
android.gradle_dependencies = com.google.android.gms:play-services-code-scanner:16.1.0
android.enable_androidx = True

android.extra_manifest_application_arguments = extra_manifest_application_arguments.xml

p4a.branch = v2024.01.21

[buildozer]
log_level = 2
warn_on_root = 1

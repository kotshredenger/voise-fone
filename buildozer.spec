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

# INTERNET: связь с ПК. RECORD_AUDIO: запись голоса. Камера не нужна: QR читает сканер Google Play services.
android.permissions = INTERNET,RECORD_AUDIO
android.api = 34
android.minapi = 24
android.archs = arm64-v8a
android.accept_sdk_license = True

# Java-классы: запись звука (Recorder) и сканер QR (Scanner)
android.add_src = java
android.gradle_dependencies = com.google.android.gms:play-services-code-scanner:16.1.0
android.enable_androidx = True

# Обычный http в локальной сети: без этого Android блокирует такие запросы
android.extra_manifest_application_arguments = extra_manifest_application_arguments.xml

[buildozer]
log_level = 2
warn_on_root = 1

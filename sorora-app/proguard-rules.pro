# Modules are loaded reflectively by DexModuleHost, so their entry points cannot be
# discovered statically and must survive shrinking.
-keep class * implements com.sorora.modules.SororaModule { *; }
-keep interface com.sorora.modules.SororaModule { *; }

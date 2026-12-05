# As regras padrão (proguard-android-optimize.txt) já preservam os métodos "native".
# Reforço: a ponte JNI procura a classe Native e seus métodos pelo nome.
-keep class com.fluidsynth_personalizado.Native { *; }

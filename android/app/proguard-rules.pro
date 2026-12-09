# JNI: native Methoden werden per Namen gefunden (Java_com_exo_smai_llm_LlamaNative_*)
-keep class com.exo.smai.llm.LlamaNative {
    native <methods>;
}
# Wird aus C++ per GetMethodID(..., "onPiece", "([B)Z") aufgerufen
-keep interface com.exo.smai.llm.PieceListener { *; }
-keepclassmembers class * implements com.exo.smai.llm.PieceListener {
    boolean onPiece(byte[]);
}

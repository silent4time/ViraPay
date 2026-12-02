# Python (Chaquopy) calls these Java methods by name. Renaming them breaks the gateway.
-keep class ir.virapay.app.** { *; }

-keep class com.chaquo.python.** { *; }
-keep class com.googlecode.tesseract.android.** { *; }
-dontwarn com.chaquo.**

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

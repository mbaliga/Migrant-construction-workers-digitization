# App-specific R8 rules. kotlinx.serialization and OkHttp rules come from :core-android (consumer-rules.pro) and the
# libraries themselves. Keep crash stack traces readable in Play Console with the uploaded mapping file.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
# AppAuth ships consumer rules; nothing extra needed.

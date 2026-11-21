# ML Kit 与 Compose 由各自 consumer rules 处理；这里只保留反射入口。
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod

# 工程 JSON 模型用 org.json 手工解析（无反射），无需额外 keep。
# 若将来引入 kotlinx.serialization，需要保留 serializers：
# -keepclassmembers class app.avatarpin.** { *** Companion; }

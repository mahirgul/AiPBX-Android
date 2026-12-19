# App-specific R8 keep rules.
#
# AGP 9 (optimization { enable = true }) automatically supplies default rules for
# @JavascriptInterface methods, Parcelable CREATORs, enums, Views, and Android
# components via AAPT2. Gson 2.13+, OkHttp 4.12+, Kotlinx Coroutines, AndroidX,
# and Firebase Messaging all ship their own consumer keep rules (Gson retains
# referenced @SerializedName fields and generic signatures in R8 full mode).
#
# Add only narrow, class-specific rules here if a future feature uses direct
# reflection not already covered by annotations or library consumer rules.

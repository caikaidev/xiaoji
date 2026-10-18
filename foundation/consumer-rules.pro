# 更新信息通过 Gson 反射解析，保留字段名
-keep class com.fuji.foundation.update.UpdateInfo { *; }
# 保活调度通过类名反射拉起宿主 Service
-keep class * extends com.fuji.foundation.service.KeepAliveService

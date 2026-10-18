package com.fuji.foundation.update

import androidx.core.content.FileProvider

/** 独立的 FileProvider 子类，避免与宿主自己的 FileProvider 声明冲突。 */
class UpdateFileProvider : FileProvider()

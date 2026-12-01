package com.hinnka.mycamera.gallery

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract

enum class PhotoSavePath(val relativePath: String?) {
    DCIM_PHOTON(Environment.DIRECTORY_DCIM + "/PhotonCamera"),
    EXTERNAL_TREE(null);

    companion object {
        private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        private const val PRIMARY_VOLUME_PREFIX = "primary:"

        fun fromPersistedName(name: String?): PhotoSavePath {
            return entries.firstOrNull { it.name == name } ?: DCIM_PHOTON
        }

        /**
         * 若用户通过 SAF 选择的是主外部存储下可由 MediaStore 直接管理的图片目录
         *（如 DCIM/Camera、DCIM/...、Pictures/...），返回对应的 MediaStore RELATIVE_PATH；
         * 其余目录（如外置 SD 卡、Documents 等）返回 null，改由 SAF DocumentTree 直接写入。
         */
        fun resolvePrimaryMediaStoreRelativePath(treeUriString: String?): String? {
            if (treeUriString.isNullOrBlank()) return null
            val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return null
            if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY) return null

            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: return null
            if (!treeDocId.startsWith(PRIMARY_VOLUME_PREFIX)) return null

            val segments = treeDocId
                .removePrefix(PRIMARY_VOLUME_PREFIX)
                .split('/')
                .filter { it.isNotEmpty() }
            if (segments.isEmpty() || segments.any { it == "." || it == ".." }) return null

            val normalizedRoot = when {
                segments[0].equals(Environment.DIRECTORY_DCIM, ignoreCase = true) ->
                    Environment.DIRECTORY_DCIM
                segments[0].equals(Environment.DIRECTORY_PICTURES, ignoreCase = true) ->
                    Environment.DIRECTORY_PICTURES
                else -> return null
            }
            return if (segments.size == 1) {
                normalizedRoot
            } else {
                buildString {
                    append(normalizedRoot)
                    for (index in 1 until segments.size) {
                        append('/')
                        append(segments[index])
                    }
                }
            }
        }
    }
}

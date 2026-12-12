package dev.omalauncher.linux

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SnapshotReason(
    val key: String,
) {
    Update("update"),
    Manual("manual"),
    ;

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: Manual
    }
}

data class SnapshotMeta(
    val id: String,
    val createdAt: Long,
    val reason: SnapshotReason,
    val home: Boolean,
    val archive: String,
    val bytes: Long,
    val rootNative: Boolean = false,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("createdAt", createdAt)
            .put("reason", reason.key)
            .put("home", home)
            .put("archive", archive)
            .put("bytes", bytes)
            .put("rootNative", rootNative)

    companion object {
        fun fromJson(o: JSONObject) =
            SnapshotMeta(
                id = o.getString("id"),
                createdAt = o.optLong("createdAt"),
                reason = SnapshotReason.of(o.optString("reason")),
                home = o.optBoolean("home"),
                archive = o.optString("archive", "rootfs.tar.gz"),
                bytes = o.optLong("bytes"),
                rootNative = o.optBoolean("rootNative"),
            )

        fun idAt(
            millis: Long,
            taken: Collection<String>,
        ): String {
            val base = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(millis))
            return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
        }
    }
}

object SnapshotPlan {
    val BASE_EXCLUDES =
        listOf(
            "tmp/*",
            "run/*",
            "proc/*",
            "sys/*",
            "dev/*",
            "mnt/*",
            "sdcard/*",
            "var/tmp/*",
            "var/run/*",
            "var/lock/*",
            "var/cache/pacman/pkg/*",
            "var/lib/pacman/db.lck",
            "root/.local/share/omarchy/*",
            "root/.config/omalauncher/widgets/*",
            "root/.config/omalauncher/style/*",
            "root/.config/omalauncher/home/*",
            "var/lib/omalauncher/config/widgets/*",
            "var/lib/omalauncher/config/style/*",
            "var/lib/omalauncher/config/home/*",
            "root/.config/omarchy/themes/*",
            "root/.config/omarchy/backgrounds/*",
            "root/.cache/*",
            "home/*/.cache/*",
        )

    private val SAFE_ID = Regex("^[A-Za-z0-9._-]+$")

    fun isValidId(id: String): Boolean = SAFE_ID.matches(id) && id != "." && id != ".."

    fun excludes(includeHome: Boolean): List<String> =
        if (includeHome) BASE_EXCLUDES else BASE_EXCLUDES + listOf("root/*", "home/*")

    fun pruneAuto(
        snapshots: List<SnapshotMeta>,
        keep: Int,
    ): List<SnapshotMeta> {
        val auto = snapshots.filter { it.reason == SnapshotReason.Update }.sortedByDescending { it.createdAt }
        return if (auto.size <= keep) emptyList() else auto.drop(keep)
    }

    fun formatBytes(bytes: Long): String =
        when {
            bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> "${bytes shr 20} MB"
            bytes >= 1L shl 10 -> "${bytes shr 10} KB"
            else -> "$bytes B"
        }
}

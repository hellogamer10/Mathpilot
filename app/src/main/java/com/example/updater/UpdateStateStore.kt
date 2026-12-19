package com.example.updater

import android.content.Context
import org.json.JSONObject

/**
 * Isolated updater state persistence (`quizpilot_updater_state`).
 * Completely separate from API keys, DataStore settings, and the calculation history database.
 */
class UpdateStateStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    var lastCheckAtMillis: Long
        get() = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CHECK_MS, value).apply()

    var latestSourceCommit: String
        get() = prefs.getString(KEY_LATEST_SOURCE_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LATEST_SOURCE_COMMIT, value).apply()

    var lastRelevantCommit: String
        get() = prefs.getString(KEY_LAST_RELEVANT_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_RELEVANT_COMMIT, value).apply()

    var latestBuiltCommit: String
        get() = prefs.getString(KEY_LATEST_BUILT_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LATEST_BUILT_COMMIT, value).apply()

    var lastChangedFileCount: Int
        get() = prefs.getInt(KEY_LAST_CHANGED_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_CHANGED_COUNT, value).apply()

    var lastChangedFilesSummary: String
        get() = prefs.getString(KEY_LAST_CHANGED_SUMMARY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_CHANGED_SUMMARY, value).apply()

    var dismissedCommit: String
        get() = prefs.getString(KEY_DISMISSED_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DISMISSED_COMMIT, value).apply()

    var pendingTargetVersionCode: Int
        get() = prefs.getInt(KEY_PENDING_VERSION_CODE, -1)
        set(value) = prefs.edit().putInt(KEY_PENDING_VERSION_CODE, value).apply()

    var pendingTargetCommit: String
        get() = prefs.getString(KEY_PENDING_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PENDING_COMMIT, value).apply()

    var lastVerifiedVersionCode: Int
        get() = prefs.getInt(KEY_LAST_VERIFIED_VERSION_CODE, -1)
        set(value) = prefs.edit().putInt(KEY_LAST_VERIFIED_VERSION_CODE, value).apply()

    var lastVerifiedCommit: String
        get() = prefs.getString(KEY_LAST_VERIFIED_COMMIT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_VERIFIED_COMMIT, value).apply()

    var postUpdateStatus: PostUpdateVerificationStatus
        get() {
            val raw = prefs.getString(KEY_POST_UPDATE_STATUS, PostUpdateVerificationStatus.NONE.name)
            return runCatching { PostUpdateVerificationStatus.valueOf(raw ?: "") }
                .getOrDefault(PostUpdateVerificationStatus.NONE)
        }
        set(value) = prefs.edit().putString(KEY_POST_UPDATE_STATUS, value.name).apply()

    var postUpdateMessage: String
        get() = prefs.getString(KEY_POST_UPDATE_MESSAGE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_POST_UPDATE_MESSAGE, value).apply()

    var lastCleanupSummary: String
        get() = prefs.getString(KEY_LAST_CLEANUP_SUMMARY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_CLEANUP_SUMMARY, value).apply()

    var lastGithubBuildStatus: String
        get() = prefs.getString(KEY_LAST_GH_BUILD_STATUS, "Unknown") ?: "Unknown"
        set(value) = prefs.edit().putString(KEY_LAST_GH_BUILD_STATUS, value).apply()

    var lastPromptDecisionReason: String
        get() = prefs.getString(KEY_LAST_PROMPT_REASON, "Not evaluated yet.") ?: "Not evaluated yet."
        set(value) = prefs.edit().putString(KEY_LAST_PROMPT_REASON, value).apply()

    fun saveCachedManifest(manifest: UpdateManifest) {
        val obj = JSONObject().apply {
            put("status", manifest.status)
            put("commit", manifest.commit)
            put("versionCode", manifest.versionCode)
            put("versionName", manifest.versionName)
            put("artifactFormat", manifest.artifactFormat)
            put("apkFilename", manifest.apkFilename)
            put("artifactUrl", manifest.resolvedArtifactUrl)
            put("apkUrl", manifest.apkUrl)
            put("zipSha256", manifest.zipSha256)
            put("apkSha256", manifest.resolvedApkSha256)
            put("sha256", manifest.sha256)
            put("signingCertificate", manifest.signingCertificate)
            put("buildTimestamp", manifest.buildTimestamp)
            put("changedFileCount", manifest.changedFileCount)
            put("changedFilesSummary", manifest.changedFilesSummary)
            put("description", manifest.description)
        }
        prefs.edit().putString(KEY_CACHED_MANIFEST, obj.toString()).apply()
    }

    fun loadCachedManifest(): UpdateManifest? {
        val raw = prefs.getString(KEY_CACHED_MANIFEST, null) ?: return null
        return AppUpdateManager.parseManifestJson(raw)
    }

    fun clearPendingInstallTarget() {
        prefs.edit()
            .remove(KEY_PENDING_VERSION_CODE)
            .remove(KEY_PENDING_COMMIT)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "quizpilot_updater_state"
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_LAST_CHECK_MS = "last_check_ms"
        private const val KEY_LATEST_SOURCE_COMMIT = "latest_source_commit"
        private const val KEY_LAST_RELEVANT_COMMIT = "last_relevant_commit"
        private const val KEY_LATEST_BUILT_COMMIT = "latest_built_commit"
        private const val KEY_LAST_CHANGED_COUNT = "last_changed_file_count"
        private const val KEY_LAST_CHANGED_SUMMARY = "last_changed_summary"
        private const val KEY_DISMISSED_COMMIT = "dismissed_commit"
        private const val KEY_PENDING_VERSION_CODE = "pending_target_version_code"
        private const val KEY_PENDING_COMMIT = "pending_target_commit"
        private const val KEY_LAST_VERIFIED_VERSION_CODE = "last_verified_version_code"
        private const val KEY_LAST_VERIFIED_COMMIT = "last_verified_commit"
        private const val KEY_POST_UPDATE_STATUS = "post_update_status"
        private const val KEY_POST_UPDATE_MESSAGE = "post_update_message"
        private const val KEY_LAST_CLEANUP_SUMMARY = "last_cleanup_summary"
        private const val KEY_LAST_GH_BUILD_STATUS = "last_gh_build_status"
        private const val KEY_LAST_PROMPT_REASON = "last_prompt_decision_reason"
        private const val KEY_CACHED_MANIFEST = "cached_manifest_json"
    }
}

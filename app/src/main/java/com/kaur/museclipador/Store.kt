package com.kaur.museclipador

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persistência local: perfis em JSON, configurações em SharedPreferences. */
object Store {
    private fun profilesFile(ctx: Context) = File(ctx.filesDir, "profiles.json")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun loadProfiles(ctx: Context): MutableList<Profile> {
        val f = profilesFile(ctx)
        if (!f.exists()) {
            val defaults = mutableListOf(
                Profile.default("Free Fire", "com.dts.freefireth"),
                Profile.default("PUBG Mobile", "com.tencent.ig")
            )
            saveProfiles(ctx, defaults)
            return defaults
        }
        val profiles = runCatching {
            val arr = JSONArray(f.readText())
            MutableList(arr.length()) { Profile.fromJson(arr.getJSONObject(it)) }
        }.getOrElse { mutableListOf(Profile.default("Free Fire", "com.dts.freefireth")) }
        // Migração: suspender padrão vira X (era Alt), uma vez só.
        val p = prefs(ctx)
        if (!p.getBoolean("suspendKeyXMigrated", false)) {
            profiles.forEach { profile ->
                profile.nodes.forEach { node ->
                    if (node.suspendKeyCode == android.view.KeyEvent.KEYCODE_ALT_LEFT) {
                        node.suspendKeyCode = android.view.KeyEvent.KEYCODE_X
                    }
                }
            }
            saveProfiles(ctx, profiles)
            p.edit().putBoolean("suspendKeyXMigrated", true).apply()
        }
        return profiles
    }

    fun saveProfiles(ctx: Context, profiles: List<Profile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        profilesFile(ctx).writeText(arr.toString())
    }

    fun exportProfile(profile: Profile): String = profile.toJson().toString(2)

    fun importProfile(json: String): Profile = Profile.fromJson(JSONObject(json))

    fun activeProfileId(ctx: Context): String? = prefs(ctx).getString("activeProfile", null)
    fun setActiveProfileId(ctx: Context, id: String) =
        prefs(ctx).edit().putString("activeProfile", id).apply()

    fun activeProfile(ctx: Context): Profile {
        val profiles = loadProfiles(ctx)
        return profiles.firstOrNull { it.id == activeProfileId(ctx) } ?: profiles.first()
    }

    fun loadSettings(ctx: Context): AppSettings {
        val p = prefs(ctx)
        // Migração v1.8: cursor é clicou-mostra/clicou-some, mesmo se a
        // versão antiga salvou "segurar" no aparelho.
        if (!p.getBoolean("cursorToggleMigrated", false)) {
            p.edit().putBoolean("holdToShowCursor", false)
                .putBoolean("cursorToggleMigrated", true).apply()
        }
        return AppSettings(
            mouseSensitivity = p.getFloat("mouseSensitivity", 1.6f),
            adsSensitivity = p.getFloat("adsSensitivity", 0.9f),
            pollingHz = p.getInt("pollingHz", 120),
            recoilControl = p.getFloat("recoilControl", 0f),
            scrollSpeed = p.getFloat("scrollSpeed", 1f),
            invertX = p.getBoolean("invertX", false),
            invertY = p.getBoolean("invertY", false),
            commandDelayMs = p.getLong("commandDelayMs", 0),
            typingMode = p.getBoolean("typingMode", false),
            showFloatingIcon = p.getBoolean("showFloatingIcon", true),
            showNodesInGame = p.getBoolean("showNodesInGame", true),
            vibration = p.getBoolean("vibration", false),
            cursorColor = p.getInt("cursorColor", 0xFFFF7A1A.toInt()),
            cursorSizeDp = p.getFloat("cursorSizeDp", 26f),
            cursorStyle = p.getInt("cursorStyle", 0),
            holdToShowCursor = p.getBoolean("holdToShowCursor", false),
            limitMouseArea = p.getBoolean("limitMouseArea", false),
            releaseWhileMoving = p.getBoolean("releaseWhileMoving", false),
            preciseAim = p.getBoolean("preciseAim", false)
        )
    }

    fun saveSettings(ctx: Context, s: AppSettings) {
        prefs(ctx).edit()
            .putFloat("mouseSensitivity", s.mouseSensitivity)
            .putFloat("adsSensitivity", s.adsSensitivity)
            .putInt("pollingHz", s.pollingHz)
            .putFloat("recoilControl", s.recoilControl)
            .putFloat("scrollSpeed", s.scrollSpeed)
            .putBoolean("invertX", s.invertX)
            .putBoolean("invertY", s.invertY)
            .putLong("commandDelayMs", s.commandDelayMs)
            .putBoolean("typingMode", s.typingMode)
            .putBoolean("showFloatingIcon", s.showFloatingIcon)
            .putBoolean("showNodesInGame", s.showNodesInGame)
            .putBoolean("vibration", s.vibration)
            .putInt("cursorColor", s.cursorColor)
            .putFloat("cursorSizeDp", s.cursorSizeDp)
            .putInt("cursorStyle", s.cursorStyle)
            .putBoolean("holdToShowCursor", s.holdToShowCursor)
            .putBoolean("limitMouseArea", s.limitMouseArea)
            .putBoolean("releaseWhileMoving", s.releaseWhileMoving)
            .putBoolean("preciseAim", s.preciseAim)
            .apply()
    }

    // Conta local + sorteio local (sem servidor próprio; dados ficam no aparelho)
    fun accountName(ctx: Context) = prefs(ctx).getString("accountName", "") ?: ""
    fun setAccountName(ctx: Context, name: String) =
        prefs(ctx).edit().putString("accountName", name).apply()

    fun points(ctx: Context) = prefs(ctx).getInt("points", 0)
    fun addPoints(ctx: Context, delta: Int): Int {
        val v = points(ctx) + delta
        prefs(ctx).edit().putInt("points", v).apply()
        return v
    }

    fun lastLotteryDay(ctx: Context) = prefs(ctx).getString("lastLotteryDay", "") ?: ""
    fun setLastLotteryDay(ctx: Context, day: String) =
        prefs(ctx).edit().putString("lastLotteryDay", day).apply()
}

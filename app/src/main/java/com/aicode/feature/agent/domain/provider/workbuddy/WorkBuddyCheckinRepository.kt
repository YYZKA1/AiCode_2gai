package com.aicode.feature.agent.domain.provider.workbuddy

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/** 签到状态持久化：按 providerId 记录上次签到日期（yyyy-MM-dd）。 */
@Singleton
class WorkBuddyCheckinRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 是否已在今天签过到。 */
    fun hasCheckedInToday(providerId: String): Boolean {
        val last = prefs.getString(keyFor(providerId), null) ?: return false
        return last == today()
    }

    /** 记录今天已签到。 */
    fun markCheckedIn(providerId: String) {
        prefs.edit().putString(keyFor(providerId), today()).apply()
    }

    /** 清掉签到记录（注销时用）。 */
    fun clear(providerId: String) {
        prefs.edit().remove(keyFor(providerId)).apply()
    }

    private fun keyFor(providerId: String) = "last_checkin_date_$providerId"
    private fun today() = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

    private companion object {
        const val PREFS_NAME = "workbuddy_checkin"
    }
}

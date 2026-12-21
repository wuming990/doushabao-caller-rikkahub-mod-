package me.rerere.rikkahub

import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** v1074：启动后、未打开任何功能页时，前台服务发通知所需的渠道就应存在。
 * 在全新测试安装上运行；不删除渠道，也不要求用户开启通知或恢复默认偏好。
 */
@RunWith(AndroidJUnit4::class)
class ForegroundNotificationChannelTest {
    @Test
    fun mediaCreationCanPostBeforeOpeningTheMediaPage() {
        assertRegistered(MEDIA_CREATION_NOTIFICATION_CHANNEL_ID)
    }

    @Test
    fun memoryConsolidationCanPostBeforeOpeningAssistantSettings() {
        assertRegistered(MEMORY_DREAM_NOTIFICATION_CHANNEL_ID)
    }

    private fun assertRegistered(channelId: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull("Missing foreground service channel: $channelId", manager.getNotificationChannel(channelId))
    }
}

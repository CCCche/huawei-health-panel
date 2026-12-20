package xyz.orachen.health.panel

import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** Health Connect permission rationale screen (required by the Health Connect integration guidelines). */
class HealthConnectRationaleActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlertDialog.Builder(this)
            .setTitle("Health Connect 数据说明")
            .setMessage(
                "Health Panel 只会把你本机已同步的健康数据（步数、距离、活动热量、基础代谢、心率、静息心率、HRV、血氧、呼吸频率、睡眠、运动训练、体重与身体成分、体温）写入 Android Health Connect，用于在你授权的其他健康应用中查看。\n\n写入由你在「更多 → Health Connect」中开启；数据不会因此上传到任何服务器（除非你另行启用 AI 解读）。",
            )
            .setPositiveButton("知道了") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}

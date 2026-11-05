package com.jack.lockdeck.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.jack.lockdeck.R
import com.jack.lockdeck.action.QuickAction
import com.jack.lockdeck.data.Store
import com.jack.lockdeck.launch.LaunchTrampolineActivity

/**
 * 控制中心磁贴的公共实现：点一下就跑一个动作。
 *
 * HyperOS 的控制中心不是 AOSP 那套，但第三方 TileService 仍然能被识别
 * （实测小红书、抖音的磁贴加进去后正常显示），所以这条路走得通。
 * 用户在「编辑」里把磁贴拖到前两行即可。
 *
 * 关键坑：磁贴的 onClick 里**不能**直接 startActivity。
 * TileService 进程没有可见 Activity，会被系统判定为「后台启动 Activity」直接拦掉
 * （logcat: Background activity launch blocked! BAL_BLOCK），表现就是点了没反应。
 * 必须走 startActivityAndCollapse(PendingIntent)：系统认这个来源，才会放行并收起面板。
 */
abstract class BaseActionTileService : TileService() {

    /** 1 或 2，对应设置页里的「磁贴 1 / 磁贴 2」 */
    abstract val slot: Int

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val id = Store.getTileAction(this, slot)
        android.util.Log.i("LSW", "tile$slot click -> $id")

        if (id == QuickAction.REFRESH) {
            // 刷新不需要界面，广播即可
            sendBroadcast(
                Intent(this, com.jack.lockdeck.notify.RefreshReceiver::class.java).apply {
                    action = com.jack.lockdeck.notify.RefreshReceiver.ACTION_REFRESH
                }
            )
            return
        }

        if (!QuickAction.isAvailable(this, id)) {
            android.util.Log.w("LSW", "tile$slot 目标未安装: $id")
            refreshTile()
            return
        }

        val trampoline = Intent(this, LaunchTrampolineActivity::class.java).apply {
            putExtra(LaunchTrampolineActivity.EXTRA_ACTION, id)
            putExtra(LaunchTrampolineActivity.EXTRA_ZONE, "tile$slot")
        }
        val pi = PendingIntent.getActivity(
            this,
            1000 + slot,
            trampoline,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 系统会收起控制中心，并把这次启动当作"用户点的"，不会被 BAL 拦
        runCatching { startActivityAndCollapse(pi) }
            .onFailure { android.util.Log.e("LSW", "tile$slot startActivityAndCollapse failed", it) }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val id = Store.getTileAction(this, slot)
        tile.label = QuickAction.label(this, id)
        tile.state = if (QuickAction.isAvailable(this, id)) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        tile.icon = iconFor(id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = QuickAction.shortLabel(this, id)
        }
        tile.updateTile()
    }

    /**
     * 磁贴图标：直接用微信 / 支付宝的 logo 轮廓。
     *
     * ## 为什么是「轮廓」而不是原图
     *
     * HyperOS 的控制中心会把第三方磁贴图标**统一染成单色**。这一点这次
     * 又验了一遍，还分了两种画法对照：
     *
     * | 画法 | 结果 |
     * |---|---|
     * | 纯红**矢量**方块 | 渲染成纯白 |
     * | 纯红**位图**方块 | 渲染成纯白 |
     *
     * 也就是说染色发生在系统那一层，换矢量还是位图都躲不掉，微信的绿底、
     * 支付宝的蓝底到了控制中心一律变白。所以「彩色 logo」这条路是死的。
     *
     * 但染色只改颜色、**不改形状**。于是这里不去搬原图，而是从两个 App
     * 的启动图标里把**白色那部分**抠出来（微信的双气泡 + 四只眼睛、
     * 支付宝的「支」字），做成带透明底的单色剪影。染白之后正好就是它本来的样子，
     * 比原来那个「扫码框 + 小角标」的形状好认得多——两个都是扫码，
     * 除了一小块角标几乎没区别，那才是之前「不明显」的根源。
     *
     * 剪影按 `drawable-nodpi` 放 192×192 PNG，图形本身只占画布约七成。
     *
     * 那圈留白是故意的：图标进圆圈是**居中裁圆**的，图形顶到画布边缘就会被
     * 圆圈切掉——第一版就是这样，微信的两个气泡和「支」字的撇都被削掉了。
     *
     * `nodpi` 也必要：放进 `xhdpi` 之类的目录会被系统按密度再放大一次，
     * 在 520dpi 的机器上直接糊掉。
     */
    private fun iconFor(id: String): Icon {
        val res = when (id) {
            // 扫一扫：用各自的 logo 轮廓，一眼能分清谁是谁
            QuickAction.ALIPAY_SCAN -> R.drawable.ic_logo_alipay
            QuickAction.WECHAT_SCAN -> R.drawable.ic_logo_wechat
            // 收付款用同一个卡片图标：两家在这一步长得一样，
            // 硬要区分反而要再造两个符号，不如都让它读作「付款」
            QuickAction.ALIPAY_PAY, QuickAction.WECHAT_PAY -> R.drawable.ic_tile_pay
            else -> R.drawable.ic_tile_app
        }
        return Icon.createWithResource(this, res)
    }
}

/** 磁贴 1，默认支付宝扫一扫 */
class Tile1Service : BaseActionTileService() {
    override val slot: Int = 1
}

/** 磁贴 2，默认微信扫一扫 */
class Tile2Service : BaseActionTileService() {
    override val slot: Int = 2
}

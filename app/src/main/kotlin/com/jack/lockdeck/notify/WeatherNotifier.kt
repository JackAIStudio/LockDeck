package com.jack.lockdeck.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jack.lockdeck.R
import com.jack.lockdeck.action.QuickAction
import com.jack.lockdeck.data.Store
import com.jack.lockdeck.data.Weather
import com.jack.lockdeck.data.WeatherRepo
import com.jack.lockdeck.launch.LaunchTrampolineActivity

/**
 * 通知栏天气信息。
 *
 * ## 定位：**信息在上，入口藏进长按**
 *
 * 扫一扫、收付款这些「点一下要发生点什么」的动作，主要归控制中心磁贴；
 * 通知栏的主体仍然只回答「现在几度、今天什么天」——一行标题、一行正文，
 * 系统怎么排版它就怎么显示，不折叠。
 *
 * 但通知上一直挂着两个扫一扫按钮（`addAction`）：不点开的时候它们被
 * HyperOS 折成一行「支付宝扫一扫 微信扫一扫」的文字，长按通知才展开成
 * 两个真正可点的按钮。这是**唯一能放进通知的入口**，代价是它默认不可见。
 *
 * ## 实测：为什么只能是长按（2026-11 真机复验）
 *
 * - `addAction` 的按钮在 HyperOS 上**不会平铺**在卡片上，只以一行文字出现；
 *   长按通知后弹出的面板里，两个按钮才完整可点（见下方截图对照）
 * - 同一个 App 挂三条独立通知**做不到并排**：系统按包名自动聚成
 *   `g:Aggregate_SilentSection`，两条以上就合成一张卡的三行，点开才散开。
 *   客户端设 `setGroup` 各不同也没用，是系统层的聚合
 * - 所以「把控制中心搬进通知栏」只有一条路：一条通知 + 长按出按钮。
 *   想要三条独立卡、或按钮常驻可见，客户端做不到。
 *
 * 两个按钮各自独立 `PendingIntent`（requestCode 不同，否则后者会覆盖前者），
 * 都在设置页可改绑（zone = `scan1` / `scan2`），关掉开关就退回纯天气一行。
 *
 * ## 这些参数不能随便动（每一条都是踩出来的）
 *
 * 参照本机跑通的 JackVoice 常驻通知（`jackvoice_resident`）：
 *
 * - **绝不用 setCustomContentView**：用过 RemoteViews 的通知，
 *   extras 里会带 `android.contains.customView=true`。MIUI 读不懂自定义
 *   布局里的文案，就把它当「低价值通知」折叠进「更多通知」。
 *   实测这是折叠的主因，比 importance 影响更大。
 * - **importance 用 LOW**：LOW 不进「静默通知」折叠区，也不响不震。
 *   之前为了「显眼」提到 DEFAULT，反而更吵、还更容易被当垃圾。
 *   代价是 **LOW 的通知不在状态栏显示图标**（Android 原生行为，不是 MIUI
 *   特有：下拉栏和通知卡里照常有，只是收起后左上角那里不占位）。
 *   实测把通道换成 IMPORTANCE_DEFAULT 后，同一个 setSmallIcon 立刻会在
 *   时间右边出现；但如果想要「安静但常驻」，保持 LOW 才是对的。
 * - **setSilent(true)**：和 LOW 配套，刷新时不吭声。
 * - **前台服务**：普通通知在 HyperOS 上会被降级／限流，只有带
 *   FOREGROUND_SERVICE 标记的常驻通知能稳稳待在左边下拉第一屏。
 *   真正调 startForeground 的是 [WeatherForegroundService]。
 *
 * ## 一条实测结论：这条通知**上不了锁屏**
 *
 * HyperOS 3（Redmi Turbo 5 / OS3.0 / Android 16）的锁屏通知由 SystemUI 的
 * `KeyguardCoordinator` + `MiuiNotifCoordinator` 两个过滤器决定，
 * 第三方应用默认被判成 `keyguard=false`，只进下拉栏、不进锁屏。
 *
 * **下列变量已逐一排除，全都不是原因**（2026-11 真机复测）：
 * - 勿扰模式：关掉勿扰后普通第三方通知照样上不去
 * - importance：LOW / DEFAULT / HIGH 三档结果一致
 * - 静音：`setSilent(true)` / `false` 结果一致
 * - 系统「锁屏通知」档位：改成「显示无声通知」后仍然上不去
 * - 焦点通知 / 超级岛：带 `miui.focus.param` 能拿到 `focusType=PARAMS`，
 *   但锁屏依旧被 `KeyguardCoordinator` 过滤；本机真实样本「九号出行」
 *   的电池岛同样上不了锁屏
 *
 * 唯一决定因素是 MIUI 按应用下发的锁屏权限，App 侧无法用参数绕过。
 * 详见 [LockScreenCheck]（那里有可复现的自检入口）。
 *
 * 早期版本为了在锁屏上显示天气，用无障碍服务画了一层 TYPE_ACCESSIBILITY_OVERLAY
 * 浮层。那玩意儿会盖在别人通知上、还要每 1.5 秒轮询一次无障碍节点树，
 * 又丑又卡，已经整个删掉。**不要再往那个方向走。**
 */
object WeatherNotifier {

    /**
     * 天气信息通道。v5：从自定义卡片改回纯原生（见类注释）。
     *
     * 通道 ID 里的版本号不是随便加的：importance、响铃这些通道级属性
     * Android 不允许原地改（用户手动改过的还会被锁定），只能换新 ID 重建。
     */
    const val CHANNEL_ID = "lsw_weather_v5"

    /** 点击整条通知：打开天气 App */
    private const val RC_MAIN = 100
    private const val RC_REPOST = 106
    /** 长按露出的两个按钮，各自独立的 requestCode，否则 PendingIntent 会互相覆盖 */
    private const val RC_SCAN_ALIPAY = 107
    private const val RC_SCAN_WECHAT = 108

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "天气",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "在通知栏与锁屏常驻显示当前天气"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    fun build(ctx: Context, w: Weather?): Notification {
        ensureChannel(ctx)
        return buildOnChannel(ctx, CHANNEL_ID, ongoing = true, w = w)
    }

    /**
     * 用指定 channel 构建通知。
     *
     * 前台服务通知必须与 startForeground 传入的 Notification 使用同一个 channel，
     * 否则 Android 会直接抛异常。
     */
    fun buildOnChannel(
        ctx: Context,
        channelId: String,
        ongoing: Boolean,
        w: Weather? = Store.loadWeather(ctx),
    ): Notification {
        // 必须在 startForeground 之前把通道建好，否则系统会甩
        // CannotPostForegroundServiceNotificationException: Bad notification。
        ensureChannel(ctx)
        // 标题写天气，正文一行放下「今日温度区间 + 城市」。
        // 不塞降雨概率：带上它就折成两行，跟 JackVoice 那种
        // 「标题一行 + 正文一行」的干净样式就不一样了。
        // 想看降雨概率就点开通知进天气 App。
        //
        // 唯一的例外是**有雨**：那是「现在得决定带不带伞」的信息，
        // 比温度区间重要，所以压过温度区间顶到标题。
        // 注意它不只是「马上要下」——2 小时以外的第一场也算（「明天 2 点前后有雨」），
        // 那种带「（预报）」味道的说法由 [Weather.nextRain] 统一给出，这里不筛。
        // 没雨的时候还是原来那两行，不占地方。
        val rain = w?.nextRain
        val title = when {
            rain != null -> rain.headline
            w != null -> "${w.tempNow}° ${w.description}"
            else -> "正在获取天气"
        }
        val detail = if (w == null) {
            "点开可手动刷新"
        } else {
            buildString {
                if (rain == null) {
                    append("今日 ${w.tempMin}°~${w.tempMax}°")
                } else {
                    append("${w.tempNow}° ${w.description} · 今日 ${w.tempMin}°~${w.tempMax}°")
                }
                if (w.place.isNotBlank()) append(" · ").append(w.place)
            }
        }

        // 整条通知点开 = 天气；长按露出的两个按钮 = 扫一扫。
        val mainAction = Store.getTarget(ctx, "main") ?: QuickAction.openApp(QuickAction.PKG_WEATHER)

        val b = NotificationCompat.Builder(ctx, channelId)
            .setSmallIcon(R.drawable.ic_stat_lockdeck)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setOngoing(ongoing)         // 常驻，点不掉 X
            .setOnlyAlertOnce(true)      // 刷新不重复打扰
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(actionPendingIntent(ctx, mainAction, RC_MAIN))
            // OnGoing 只是不给 X，MIUI 上左滑照样能划掉；划掉立刻补回来。
            .setDeleteIntent(repostPendingIntent(ctx))

        // 两个扫一扫按钮。它们是 addAction，在 HyperOS 上不会平铺在卡片里，
        // 只折成一行小字；**长按通知**弹出的面板里才是两个真正可点的按钮。
        // 想让它常驻可见是做不到的——见类注释「实测」那一节。
        //
        // 文案直接用 QuickAction.label：长按面板里横着放两个胶囊，系统会自己
        // 收窄，「支付宝扫一扫」实测正好放得下，不需要再造一套更短的叫法。
        if (Store.isScanActionsEnabled(ctx)) {
            alipayAction(ctx)?.let { a ->
                b.addAction(iconFor(a), QuickAction.label(ctx, a), actionPendingIntent(ctx, a, RC_SCAN_ALIPAY))
            }
            wechatAction(ctx)?.let { a ->
                b.addAction(iconFor(a), QuickAction.label(ctx, a), actionPendingIntent(ctx, a, RC_SCAN_WECHAT))
            }
        }

        return b.build()
    }

    /** 按钮图标：扫一扫用那家的剪影，其余用通用的那块。 */
    private fun iconFor(id: String): Int = when (id) {
        QuickAction.ALIPAY_SCAN -> R.drawable.ic_tile_scan_alipay
        QuickAction.WECHAT_SCAN -> R.drawable.ic_tile_scan_wechat
        QuickAction.ALIPAY_PAY, QuickAction.WECHAT_PAY -> R.drawable.ic_tile_pay
        else -> R.drawable.ic_tile_app
    }

    fun show(ctx: Context, w: Weather?) {
        if (!Store.isEnabled(ctx)) return
        // 只保留一条：统一走前台服务那条（id=1002）。
        WeatherForegroundService.refresh(ctx, w)
    }

    fun cancel(ctx: Context) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(WeatherForegroundService.NOTIF_ID) }
    }

    // ---------------------------------------------------------------- intents

    /**
     * 把动作包成 PendingIntent。
     *
     * 必须走 LaunchTrampolineActivity：锁屏上直接把目标 Intent 塞进
     * PendingIntent.getActivity，系统会挂起这次启动，用户得自己上滑，
     * 看起来就是「点了没反应」。
     */
    private fun actionPendingIntent(ctx: Context, actionId: String, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, LaunchTrampolineActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(LaunchTrampolineActivity.EXTRA_ACTION, actionId)
        }
        return PendingIntent.getActivity(
            ctx, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * 通知被左滑划掉后，立刻把常驻通知重新挂上去。
     *
     * OnGoing 只是不让点 X，左滑在 MIUI 上仍然能划掉。
     * 只补一次、不做循环重试——用户真要它消失就去设置里关开关。
     */
    private fun repostPendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, RefreshReceiver::class.java).apply {
            action = RefreshReceiver.ACTION_REPOST
        }
        return PendingIntent.getBroadcast(
            ctx, RC_REPOST, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    const val WEATHER = QuickAction.PKG_WEATHER

    /**
     * 两个扫一扫按钮各自绑哪个动作。
     *
     * 默认就是支付宝 / 微信扫一扫；用户在设置页可以把按钮改成别的
     * （刷新、开某个 App），复用 `Store` 里原有的 `tgt_scan1` / `tgt_scan2`。
     *
     * 返回 null = 这个槽位被明确关掉了，那条 addAction 就不加。
     * **必须区分「没配过」和「配成了不显示」**：前者回落到默认按钮，
     * 后者什么都不加。混在一起的话，用户选了「不绑定」反而会看到一个
     * 默认按钮弹出来，等于他的选择被无声吃掉了。
     */
    private fun alipayAction(ctx: Context): String? =
        slotAction(ctx, ZONE_SCAN_ALIPAY, QuickAction.ALIPAY_SCAN)

    private fun wechatAction(ctx: Context): String? =
        slotAction(ctx, ZONE_SCAN_WECHAT, QuickAction.WECHAT_SCAN)

    private fun slotAction(ctx: Context, zone: String, fallback: String): String? =
        when (val stored = Store.getTarget(ctx, zone)) {
            null -> fallback          // 从没配过：给默认的扫一扫
            ACTION_NONE -> null       // 明确关掉这个槽位
            else -> stored
        }

    /** 设置页选「不绑定」时写进 `tgt_scan1/2` 的值，表示这个按钮不加。 */
    const val ACTION_NONE = "none"

    /** 通知上两个按钮各自绑定的存储键 */
    const val ZONE_SCAN_ALIPAY = "scan1"
    const val ZONE_SCAN_WECHAT = "scan2"

    /** 供 UI 预览：立刻刷一次并返回（同步，仅用于 Activity 内部）。 */
    fun refreshNow(ctx: Context): Weather? {
        return when (val r = WeatherRepo.refresh(ctx)) {
            is WeatherRepo.Result.Ok -> r.weather
            // 拿不到就返回最后一份成功的快照（可能是 null），绝不补一个假位置
            else -> Store.loadWeather(ctx)
        }
    }
}

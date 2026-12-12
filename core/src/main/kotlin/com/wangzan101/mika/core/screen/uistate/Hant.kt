package com.wangzan101.mika.core.screen.uistate

/**
 * 繁体字换成简体:按钮、金额、提示语的词表都是简体写的,繁体界面(删除→刪除、结账→結帳)先换过再按同一套词表判。
 * 只收词表里用得到的字;词表加了新字,这里要跟着加。
 */
object Hant {
    internal const val TRADITIONAL =
        "個買優餘內減刪動單歷發臺後唄塊復寶實對崗應錄總報機溝點現碼確簡紅約紋細結繳羣職聯獲計訂認記論設證評該說請賬貨購費賞車轉輸運進遞錢銀銷鍵預額馬驗帳説傳尋儲註覆佈繫" +
            "開關幫這裏們來給聽寫讀電話網頁視頻圖語導時間問題號飛飯館東樂氣雲風萬兩無為還過選擊訊郵鬧鐘備書賣學會經體國華頭變樣覺讓從當長門"
    internal const val SIMPLIFIED =
        "个买优余内减删动单历发台后呗块复宝实对岗应录总报机沟点现码确简红约纹细结缴群职联获计订认记论设证评该说请账货购费赏车转输运进递钱银销键预额马验账说传寻储注复布系" +
            "开关帮这里们来给听写读电话网页视频图语导时间问题号飞饭馆东乐气云风万两无为还过选击讯邮闹钟备书卖学会经体国华头变样觉让从当长门"
    private val MAP = TRADITIONAL.zip(SIMPLIFIED).toMap()

    fun fold(text: String): String {
        if (text.none { it in MAP }) return text
        return String(CharArray(text.length) { MAP[text[it]] ?: text[it] })
    }
}

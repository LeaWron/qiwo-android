/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.input

import kotlin.math.max

/** Geometry in keyboard coordinates. [index] identifies the original key, not its list position. */
data class LetterKeyRect(
    val index: Int, val letter: Char,
    val left: Float, val top: Float, val right: Float, val bottom: Float
) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
}

object PinyinHitboxAdvisor {
    // Standard toneless syllables, plus the keyboard v spellings of ü (including j/q/x).
    internal val syllables = """
        a ai an ang ao
        ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu
        ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou cu cuan cui cun cuo
        da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo
        e ei en eng er
        fa fan fang fei fen feng fo fou fu
        ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo
        ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo
        ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun jv jvan jve jvn
        ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo
        la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve
        ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu
        na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nuo nv nve
        o ou
        pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu
        qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun qv qvan qve qvn
        ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo
        sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo
        ta tai tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun tuo
        wa wai wan wang wei wen weng wo wu
        xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun xv xvan xve xvn
        ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun
        za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo
    """.trimIndent().split(Regex("\\s+")).toSet()

    internal val prefixes = syllables.flatMap { s -> (1..s.length).map { s.take(it) } }.toSet()
    private val next = prefixes.groupBy { it.dropLast(1) }
        .mapValues { (_, values) -> values.map { it.last() }.toSet() }

    fun validNextLetters(rawInput: String): Set<Char> {
        if (rawInput.isEmpty() || rawInput.count { it == '`' } % 2 != 0 ||
            rawInput.last() !in 'a'..'z') return emptySet()
        // Apostrophes explicitly delimit syllables; other boundaries reset the trailing run.
        val run = rawInput.takeLastWhile { it in 'a'..'z' }
        val reachable = BooleanArray(run.length + 1)
        reachable[0] = true
        val result = mutableSetOf<Char>()
        for (start in run.indices) {
            if (!reachable[start]) continue
            for (end in start + 1..minOf(run.length, start + 6)) {
                if (run.substring(start, end) in syllables) reachable[end] = true
            }
            next[run.substring(start)]?.let(result::addAll)
        }
        if (reachable[run.length]) next[""]?.let(result::addAll)
        return result
    }

    fun resolveLetterTarget(
        x: Float, y: Float, keys: List<LetterKeyRect>, validNextChars: Set<Char>,
        edgeRatio: Float = 0.32f
    ): Int? {
        require(edgeRatio in 0f..0.5f)
        if (!x.isFinite() || !y.isFinite() || validNextChars.isEmpty()) return null
        val direct = keys.firstOrNull { it.contains(x, y) } ?: return null
        if (direct.letter !in 'a'..'z' || direct.letter in validNextChars ||
            direct.width <= 0 || direct.height <= 0) return null
        val toleranceX = direct.width * edgeRatio
        val toleranceY = direct.height * edgeRatio
        if (x > direct.left + toleranceX && x < direct.right - toleranceX &&
            y > direct.top + toleranceY && y < direct.bottom - toleranceY) return null
        val candidates = keys.filter {
            it !== direct && it.letter in 'a'..'z' && it.letter in validNextChars &&
                it.width > 0 && it.height > 0
        }.mapNotNull {
            val dx = max(max(it.left - x, x - it.right), 0f)
            val dy = max(max(it.top - y, y - it.bottom), 0f)
            if (dx > toleranceX || dy > toleranceY) null else it to (dx * dx + dy * dy)
        }.sortedBy { it.second }
        // An exact tie carries no evidence in favor of either neighbor.
        if (candidates.size > 1 && candidates[0].second == candidates[1].second) return null
        return candidates.firstOrNull()?.first?.index
    }
}

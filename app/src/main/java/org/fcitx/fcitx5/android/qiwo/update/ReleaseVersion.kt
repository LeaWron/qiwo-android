/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.update

internal data class ReleaseVersion(val numbers: List<Long>, val preview: List<String>?) : Comparable<ReleaseVersion> {
    val isPre: Boolean get() = preview != null
    override fun compareTo(other: ReleaseVersion): Int {
        numbers.zip(other.numbers).forEach { (a,b) -> if(a!=b) return a.compareTo(b) }
        val a=preview;val b=other.preview
        if(a==null || b==null) return (a==null).compareTo(b==null)
        for(i in 0 until minOf(a.size,b.size)) {
            val x=a[i];val y=b[i]
            if(x==y) continue
            val xn=x.all(Char::isDigit);val yn=y.all(Char::isDigit)
            if(xn && yn) {
                val nx=x.trimStart('0').ifEmpty { "0" };val ny=y.trimStart('0').ifEmpty { "0" }
                val result=if(nx.length!=ny.length) nx.length.compareTo(ny.length) else nx.compareTo(ny)
                if(result!=0) return result
            } else if(xn!=yn) return if(xn) -1 else 1
            else return x.compareTo(y)
        }
        return a.size.compareTo(b.size)
    }
    companion object {
        fun parse(raw: String): ReleaseVersion? {
            val match=Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$""").matchEntire(raw.trim()) ?: return null
            val numbers=(1..3).map { match.groupValues[it].toLongOrNull() ?: return null }
            val suffix=match.groupValues[4]
            // Also support the compact rc1/rc2/rc10 spelling used in release tags.
            val preview=if(suffix.isEmpty()) null else suffix.split('.').flatMap {
                val compact=Regex("(alpha|beta|rc)(\\d+)").matchEntire(it)
                if(compact==null) listOf(it) else listOf(compact.groupValues[1],compact.groupValues[2])
            }
            return ReleaseVersion(numbers,preview)
        }
    }
}

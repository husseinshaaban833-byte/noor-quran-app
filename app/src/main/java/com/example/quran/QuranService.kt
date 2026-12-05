
package com.example.quran

import android.util.LruCache
import kotlinx.coroutines.CancellationException

/**
 * خدمة قراءة بيانات القرآن من QuranRepository الحالي.
 * لا تنشئ قاعدة بيانات ولا تعدّل ملفات JSON.
 */
class QuranService(
    private val repository: QuranRepository
) {

    companion object {
        const val MAX_CACHED_RANGE = 50
        const val MAX_RANGE_SIZE = 286

        val ALLOWED_INCLUDES = setOf(
            "tafsir",
            "translation",
            "word_meanings",
            "downloaded_tafsir"
        )
    }

    data class AyahDetails(
        val ayah: Ayah,
        val tafsir: String? = null,
        val tafsirName: String? = null,
        val translation: String? = null,
        val translationId: String? = null,
        val wordMeanings: List<WordMeaning> = emptyList()
    )

    private val ayahCache = LruCache<String, AyahDetails>(512)

    private val rangeCache =
        LruCache<String, List<AyahDetails>>(64)

    // =====================================================
    // الأخطاء
    // =====================================================

    private fun validateSurah(surahNumber: Int): Surah {
        if (surahNumber !in 1..114) {
            throw ValidationException(
                "رقم السورة يجب أن يكون بين 1 و114"
            )
        }

        return repository.getSurah(surahNumber)
            ?: throw AyahNotFoundException(
                "السورة غير موجودة: $surahNumber"
            )
    }

    private fun validateAyah(
        surah: Surah,
        ayahNumber: Int
    ) {
        if (ayahNumber !in 1..surah.ayahCount) {
            throw ValidationException(
                "رقم الآية غير صحيح. الحد الأقصى لسورة ${surah.nameAr} هو ${surah.ayahCount}"
            )
        }
    }

    private fun validateIncludes(
        include: Set<String>,
        tafsirId: String?
    ) {
        val invalid = include - ALLOWED_INCLUDES

        if (invalid.isNotEmpty()) {
            throw ValidationException(
                "خيارات غير مدعومة: ${invalid.joinToString()}"
            )
        }

        if ("downloaded_tafsir" in include) {
            if (tafsirId.isNullOrBlank()) {
                throw ValidationException(
                    "يجب تحديد معرف التفسير المحمّل"
                )
            }

            if (tafsirId !in repository.getAvailableDownloadedTafsirs()) {
                throw TafsirNotFoundException(
                    "التفسير غير متاح: $tafsirId"
                )
            }
        }
    }

    // =====================================================
    // تحميل البيانات والتحقق من المصدر
    // =====================================================

    private suspend fun prepare() {
        try {
            repository.ensureLoaded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DataSourceException(
                "تعذر تحميل بيانات القرآن من ملفات JSON: ${e.message}",
                e
            )
        }
    }

    // =====================================================
    // مفتاح الكاش
    // =====================================================

    private fun cacheKey(
        surah: Int,
        ayah: Int,
        include: Set<String>,
        tafsirId: String?
    ): String {
        return "$surah:$ayah:${include.sorted().joinToString(",")}:${tafsirId.orEmpty()}"
    }

    // =====================================================
    // تجهيز تفاصيل الآية
    // =====================================================

    private fun buildDetails(
        ayah: Ayah,
        include: Set<String>,
        tafsirId: String?
    ): AyahDetails {

        val tafsir = when {
            "downloaded_tafsir" in include ->
                repository.getDownloadedTafsir(
                    tafsirId!!,
                    ayah.surahNumber,
                    ayah.ayahNumber
                ) ?: throw TafsirNotFoundException(
                    "التفسير غير موجود للآية ${ayah.key}"
                )

            "tafsir" in include ->
                repository.getTafsirMuyassar(
                    ayah.surahNumber,
                    ayah.ayahNumber
                ).takeIf { it.isNotBlank() }
                    ?: throw TafsirNotFoundException(
                        "التفسير الميسر غير موجود للآية ${ayah.key}"
                    )

            else -> null
        }

        val translation =
            if ("translation" in include) {
                repository.getEnglishTranslation(
                    ayah.surahNumber,
                    ayah.ayahNumber
                ).takeIf { it.isNotBlank() }
                    ?: throw TranslationNotFoundException(
                        "الترجمة غير موجودة للآية ${ayah.key}"
                    )
            } else null

        val meanings =
            if ("word_meanings" in include) {
                repository.getWordMeanings(
                    ayah.surahNumber,
                    ayah.ayahNumber
                )
            } else emptyList()

        return AyahDetails(
            ayah = ayah,
            tafsir = tafsir,
            tafsirName = when {
                "downloaded_tafsir" in include -> tafsirId
                "tafsir" in include -> "muyassar"
                else -> null
            },
            translation = translation,
            translationId =
                if ("translation" in include) "en" else null,
            wordMeanings = meanings
        )
    }

    // =====================================================
    // جلب آية واحدة
    // =====================================================

    suspend fun getAyah(
        surahNumber: Int,
        ayahNumber: Int,
        include: Set<String> = emptySet(),
        tafsirId: String? = null
    ): AyahDetails {

        prepare()

        val surah = validateSurah(surahNumber)
        validateAyah(surah, ayahNumber)
        validateIncludes(include, tafsirId)

        val key = cacheKey(
            surahNumber,
            ayahNumber,
            include,
            tafsirId
        )

        ayahCache.get(key)?.let { return it }

        val ayah = surah.ayahs.getOrNull(ayahNumber - 1)
            ?: throw AyahNotFoundException(
                "الآية غير موجودة: $surahNumber:$ayahNumber"
            )

        val result = buildDetails(
            ayah,
            include,
            tafsirId
        )

        ayahCache.put(key, result)

        return result
    }

    // =====================================================
    // جلب نطاق من الآيات دفعة واحدة
    // =====================================================

    suspend fun getRange(
        surahNumber: Int,
        startAyah: Int,
        endAyah: Int,
        include: Set<String> = emptySet(),
        tafsirId: String? = null
    ): List<AyahDetails> {

        prepare()

        val surah = validateSurah(surahNumber)
        validateIncludes(include, tafsirId)

        if (
            startAyah !in 1..surah.ayahCount ||
            endAyah !in 1..surah.ayahCount ||
            startAyah > endAyah
        ) {
            throw ValidationException(
                "نطاق الآيات غير صحيح"
            )
        }

        val rangeSize = endAyah - startAyah + 1

        if (rangeSize > MAX_RANGE_SIZE) {
            throw ValidationException(
                "حجم النطاق أكبر من الحد المسموح: $MAX_RANGE_SIZE"
            )
        }

        val key =
            "range:$surahNumber:$startAyah:$endAyah:" +
                include.sorted().joinToString(",") +
                ":${tafsirId.orEmpty()}"

        if (rangeSize <= MAX_CACHED_RANGE) {
            rangeCache.get(key)?.let { return it }
        }

        // جلب الآيات من القائمة الموجودة في الذاكرة دفعة واحدة
        val ayahs = surah.ayahs.subList(
            startAyah - 1,
            endAyah
        )

        val results = ayahs.map { ayah ->
            val individualKey = cacheKey(
                surahNumber,
                ayah.ayahNumber,
                include,
                tafsirId
            )

            ayahCache.get(individualKey) ?: buildDetails(
                ayah,
                include,
                tafsirId
            ).also {
                ayahCache.put(individualKey, it)
            }
        }

        if (rangeSize <= MAX_CACHED_RANGE) {
            rangeCache.put(key, results)
        }

        return results
    }

    // =====================================================
    // جلب سورة كاملة
    // =====================================================

    suspend fun getSurah(
        surahNumber: Int,
        include: Set<String> = emptySet(),
        tafsirId: String? = null
    ): List<AyahDetails> {

        prepare()

        val surah = validateSurah(surahNumber)

        return getRange(
            surahNumber = surahNumber,
            startAyah = 1,
            endAyah = surah.ayahCount,
            include = include,
            tafsirId = tafsirId
        )
    }

    // =====================================================
    // إدارة الكاش
    // =====================================================

    fun clearCache() {
        ayahCache.evictAll()
        rangeCache.evictAll()
    }

    fun getCacheStats(): Pair<Int, Int> {
        return Pair(
            ayahCache.size(),
            rangeCache.size()
        )
    }
}

// =========================================================
// استثناءات الخدمة
// =========================================================

open class QuranServiceException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

class ValidationException(message: String) :
    QuranServiceException(message)

class AyahNotFoundException(message: String) :
    QuranServiceException(message)

class TafsirNotFoundException(message: String) :
    QuranServiceException(message)

class TranslationNotFoundException(message: String) :
    QuranServiceException(message)

class DataSourceException(
    message: String,
    cause: Throwable? = null
) : QuranServiceException(message, cause)

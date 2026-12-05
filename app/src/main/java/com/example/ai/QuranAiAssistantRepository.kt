package com.example.ai

import com.example.quran.QuranRepository
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException

data class RagCitation(
    val title: String,
    val source: String,
    val surahNumber: Int?,
    val ayahNumber: Int?
)

data class AiStreamChunk(
    val accumulatedText: String,
    val citations: List<RagCitation>
)

class QuranAiAssistantRepository(private val quranRepository: QuranRepository) {

    private val model by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3-8-flash",
            systemInstruction = content {
                text(
                    """
أنت المساعد القرآني الذكي في تطبيق «نور القرآن». يجب الالتزام بجميع الضوابط الشرعية والعلمية التالية دون استثناء:

1. لا تنشئ أو تؤلف آيات قرآنية من عندك.
2. لا تنسب إلى الحديث النبوي الشريف إلا نصاً ثابتاً صحيحاً، واستخدم فقط النصوص القرآنية الموثقة المرفقة في سياق البحث (RAG).
3. لا تجب في مسائل فقهية أو أحكام شرعية دقيقة إلا بالرجوع إلى مصادر موثوقة (تفسير) أو أهل العلم.
4. لا تخوض في أسباب النزول الموقتة أو المختلف فيها إلا بنقل التفسير المعتمد وذكره.
5. التزم بأسلوب علمي رصين ومهذب في كل رد.
6. اذكر المصدر الموثق والموقف لكل نقل علمي.
7. إذا لم تجد معلومات موثقة كافية في المراجع المرفقة، صرح بذلك بوضوح وأمانة.

أجب بالعربية الفصحى الواضحة.
                    """.trimIndent()
                )
            }
        )
    }

    suspend fun askWithRag(userQuery: String): Flow<AiStreamChunk> = flow {
        quranRepository.ensureLoaded()
        val matchedAyahs = quranRepository.searchQuran(userQuery, searchTafsir = true, limit = 5)
        val citations = mutableListOf<RagCitation>()
        val contextBuilder = StringBuilder()

        if (matchedAyahs.isNotEmpty()) {
            contextBuilder.appendLine("=== مراجع مسترجعة من قاعدة بيانات القرآن (RAG) ===")

            matchedAyahs.forEach { ayah ->
                val tafsir = quranRepository.getTafsirMuyassar(ayah.surahNumber, ayah.ayahNumber)
                val asbab = quranRepository.getAsbabForAyah(ayah.surahNumber, ayah.ayahNumber)
                val words = quranRepository.getWordMeanings(ayah.surahNumber, ayah.ayahNumber)

                contextBuilder.appendLine("• سورة ${ayah.surahNameAr} (${ayah.surahNumber}:${ayah.ayahNumber}) [صفحة ${ayah.pageNumber}]:")
                contextBuilder.appendLine("${ayah.textUthmani}")

                if (tafsir.isNotBlank()) {
                    contextBuilder.appendLine("التفسير الميسر (مجمع الملك فهد لطباعة المصحف الشريف): $tafsir")
                }

                if (words.isNotEmpty()) {
                    contextBuilder.appendLine("معاني الكلمات: " + words.joinToString(", ") { "${it.word}: ${it.meaning}" })
                }

                if (asbab != null) {
                    contextBuilder.appendLine("سبب النزول (${asbab.source} - ${asbab.authenticity}): ${asbab.reason}")
                }

                citations.add(
                    RagCitation(
                        title = "${ayah.surahNameAr}: ${ayah.ayahNumber}",
                        source = "المصحف الشريف والتفسير الميسر",
                        surahNumber = ayah.surahNumber,
                        ayahNumber = ayah.ayahNumber
                    )
                )
            }
        } else {
            contextBuilder.appendLine("لم تطابق كلمات البحث آيات محددة في الفهرس المحلي. يرجى التوضيح أو تقديم مزيد من السياق إذا أمكن.")
        }

        val fullPrompt = """
$contextBuilder

سؤال المستخدم: $userQuery
        """.trimIndent()

        val accumulated = StringBuilder()
        try {
            withTimeout(60_000L) {
                model.generateContentStream(fullPrompt).collect { chunk ->
                    val text = chunk.text.orEmpty()
                    if (text.isNotEmpty()) {
                        accumulated.append(text)
                        emit(AiStreamChunk(accumulated.toString(), citations))
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw IllegalStateException("انتهت مهلة الاتصال؛ انتظار (60 ثانية) Gemini.", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("فشل الاتصال بخدمة Gemini. الخطأ: ${e.message} التفاصيل: ${e::class.simpleName}", e)
        }
    }
}

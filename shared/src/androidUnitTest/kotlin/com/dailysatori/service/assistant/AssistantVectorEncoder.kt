package com.dailysatori.service.assistant

import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.sqrt

/** Subset of the pinned tokenizer used by the synthetic corpus: case sensitive, Chinese and punctuation split. */
internal class AssistantVectorTokenizer(vocab: File) {
    private val ids = vocab.readLines().withIndex().associate { it.value to it.index }
    private val words = Regex("""\[CLS]|\[SEP]|\[PAD]|\[MASK]|\[UNK]|[\u3400-\u9fff\uf900-\ufaff\p{P}\x21-\x2f\x3a-\x40\x5b-\x60\x7b-\x7e]|[a-zA-Z0-9]+|\S""")

    init {
        check(ids.size == 21128)
        check(tokens("日记，1268！123%。") == listOf(3189, 6381, 8024, 9022, 8156, 8013, 8604, 110, 511))
        check(tokens("[PAD][UNK][CLS][SEP][MASK]") == (0..103).filter { it == 0 || it >= 100 })
    }

    fun tokens(input: String): List<Int> = words.findAll(input).flatMap { pieces(it.value) }.toList()

    private fun pieces(word: String): List<Int> {
        ids[word]?.let { return listOf(it) }
        if (word.length > 100) return listOf(100)
        val result = ArrayList<Int>()
        var start = 0
        while (start < word.length) {
            val prefix = if (start == 0) "" else "##"
            val end = (word.length downTo start + 1).firstOrNull { prefix + word.substring(start, it) in ids }
                ?: return listOf(100)
            result.add(ids.getValue(prefix + word.substring(start, end)))
            start = end
        }
        return result
    }
}

/** Same CPU implementation on ART and JVM. The isolated launcher supplies official ORT 1.22.0. */
internal class AssistantVectorEncoder(dir: File, private val loader: ClassLoader) : AutoCloseable {
    val tokenizer = AssistantVectorTokenizer(File(dir, "vocab.txt"))
    private fun ort(name: String) = loader.loadClass("ai.onnxruntime.$name")
    private val environment = ort("OrtEnvironment")
    private val env = environment.getMethod("getEnvironment").invoke(null)
    private val tensor = ort("OnnxTensor")
    private val create = tensor.getMethod("createTensor", environment, Any::class.java)
    private val options = ort("OrtSession\$SessionOptions")
    private val session = (options.getConstructor().newInstance() as AutoCloseable).use { settings ->
        for (method in listOf("setIntraOpNumThreads", "setInterOpNumThreads"))
            options.getMethod(method, Int::class.javaPrimitiveType).invoke(settings, 1)
        environment.getMethod("createSession", String::class.java, options)
            .invoke(env, File(dir, "model_int8.onnx").path, settings) as AutoCloseable
    }
    private val run = session.javaClass.getMethod("run", Map::class.java)
    private val first = ort("OrtSession\$Result").getMethod("get", Int::class.javaPrimitiveType)
    private val buffer = tensor.getMethod("getFloatBuffer")
    private val inputs = session.javaClass.getMethod("getInputNames").invoke(session) as Set<*>

    init {
        val outputs = session.javaClass.getMethod("getOutputNames").invoke(session) as Set<*>
        println("ORT inputs=$inputs outputs=$outputs CPU=1/1")
        check("input_ids" in inputs && "attention_mask" in inputs && outputs.first() == "last_hidden_state")
    }

    fun query(text: String) = encode(tokenizer.tokens("为这个句子生成表示以用于检索相关文章：" + text))

    fun encode(pieces: List<Int>): FloatArray {
        val tokens = (listOf(101) + pieces + 102).map { it.toLong() }.toLongArray()
        check(tokens.size <= 512)
        val feed = mutableMapOf<String, AutoCloseable>()
        try {
            for (name in inputs) {
                val values = when (name) {
                    "input_ids" -> tokens
                    "attention_mask" -> LongArray(tokens.size) { 1L }
                    "token_type_ids" -> LongArray(tokens.size)
                    else -> error("unknown input")
                }
                feed[name as String] = create.invoke(null, env, arrayOf(values)) as AutoCloseable
            }
            return (run.invoke(session, feed) as AutoCloseable).use { output ->
                val states = buffer.invoke(first.invoke(output, 0)) as FloatBuffer
                check(states.remaining() == tokens.size * 512)
                val cls = FloatArray(512)
                states.get(cls)
                val norm = sqrt(dot(cls, cls))
                for (i in cls.indices) cls[i] = (cls[i] / norm).toFloat()
                check(abs(dot(cls, cls) - 1.0) < 0.00001)
                cls
            }
        } finally { feed.values.forEach { it.close() } }
    }

    override fun close() = session.close()

    companion object {
        fun dot(a: FloatArray, b: FloatArray): Double {
            var sum = 0.0
            for (i in a.indices) sum += a[i].toDouble() * b[i]
            return sum
        }
    }
}

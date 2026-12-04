package com.dubber.app

import android.content.Context
import android.media.*
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.translate.*
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.sqrt

class Seg(val s: Float, val e: Float, val x: FloatArray) { var en = ""; var ar = ""; var spk = 0 }
class SB { var a = ShortArray(1 shl 20); var n = 0; fun add(v: Short) { if (n == a.size) a = a.copyOf(n + n / 2); a[n++] = v } }

fun srt(l: List<Seg>, ar: Boolean): String {
    fun t(x: Float): String { val ms = (x * 1000).toLong(); return "%02d:%02d:%02d,%03d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000) }
    return l.withIndex().joinToString("\n") { (i, s) -> "${i + 1}\n${t(s.s)} --> ${t(s.e)}\n${if (ar) s.ar else s.en}\n" }
}

fun f0(x: FloatArray): Float {
    val fl = 640; val r = ArrayList<Float>(); var p = 0
    while (p + fl <= x.size && r.size < 150) {
        var e = 0f; for (k in 0 until fl) e += x[p + k] * x[p + k]
        if (e / fl > 1e-4f) {
            var best = 0f; var bl = 0
            for (l in 40..228) { var s = 0f; for (k in 0 until fl - l) s += x[p + k] * x[p + k + l]; if (s > best) { best = s; bl = l } }
            if (bl > 0 && best > 0.5f * e) r.add(16000f / bl)
        }
        p += 1280
    }
    r.sort(); return if (r.isEmpty()) 150f else r[r.size / 2]
}

fun rs(x: FloatArray, a: Int, b: Int): FloatArray {
    if (a == b || x.isEmpty()) return x
    return FloatArray((x.size.toLong() * b / a).toInt()) {
        val p = it.toDouble() * a / b; val i = p.toInt(); val fr = (p - i).toFloat()
        val x0 = x[min(i, x.size - 1)]; val x1 = x[min(i + 1, x.size - 1)]; x0 + (x1 - x0) * fr }
}

class Pipeline(val c: Context, val uri: Uri, val nSpk: Int, val video: Boolean, val level: Float, val log: (String) -> Unit, val prog: (Int) -> Unit) {
    val md = File(c.filesDir, "models").apply { mkdirs() }
    val out = File(c.getExternalFilesDir(null), "out").apply { deleteRecursively(); mkdirs() }
    fun m(n: String) = File(md, n).path
    fun dl(u: String) {
        val f = File(md, u.substringAfterLast('/')); if (f.exists()) return
        log("Downloading ${f.name}..."); val t = File(md, f.name + ".tmp")
        URL(u).openStream().use { i -> t.outputStream().use { i.copyTo(it) } }; t.renameTo(f)
    }

    fun decode(rate: Int): ShortArray {
        val ex = MediaExtractor(); ex.setDataSource(c, uri, null)
        val t = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        ex.selectTrack(t); val f = ex.getTrackFormat(t)
        val dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!); dec.configure(f, null, null, 0); dec.start()
        var ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT); var sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val sb = SB(); val bi = MediaCodec.BufferInfo(); var inD = false; var outD = false
        var opos = 0.0; var ii = 0L; var prev = 0f
        while (!outD) {
            if (!inD) { val ix = dec.dequeueInputBuffer(10000); if (ix >= 0) {
                val n = ex.readSampleData(dec.getInputBuffer(ix)!!, 0)
                if (n < 0) { dec.queueInputBuffer(ix, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inD = true }
                else { dec.queueInputBuffer(ix, 0, n, ex.sampleTime, 0); ex.advance() } } }
            val o = dec.dequeueOutputBuffer(bi, 10000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { val nf = dec.outputFormat; ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT); sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
            else if (o >= 0) {
                val ob = dec.getOutputBuffer(o)!!; ob.position(bi.offset); ob.limit(bi.offset + bi.size)
                val s = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                while (s.remaining() >= ch) {
                    var v = 0f; for (q in 0 until ch) v += s.get(); v /= ch
                    while (opos <= ii) { sb.add((prev + (v - prev) * (opos - (ii - 1)).toFloat()).toInt().toShort()); opos += sr.toDouble() / rate }
                    prev = v; ii++
                }
                dec.releaseOutputBuffer(o, false); if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outD = true
            }
        }
        dec.stop(); dec.release(); ex.release(); return sb.a.copyOf(sb.n)
    }

    fun encode(pcm: ShortArray, f: File) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 24000, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC); setInteger(MediaFormat.KEY_BIT_RATE, 96000); setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536) }
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC); enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
        val mux = MediaMuxer(f.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4); var tr = -1
        val bi = MediaCodec.BufferInfo(); var pos = 0; var eos = false; var done = false
        while (!done) {
            if (!eos) { val ix = enc.dequeueInputBuffer(10000); if (ix >= 0) {
                val b = enc.getInputBuffer(ix)!!; b.clear(); b.order(ByteOrder.LITTLE_ENDIAN)
                val n = min(b.capacity() / 2, pcm.size - pos); for (k in 0 until n) b.putShort(pcm[pos + k])
                val t = pos * 1_000_000L / 24000; pos += n; eos = pos >= pcm.size
                enc.queueInputBuffer(ix, 0, n * 2, t, if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0) } }
            val o = enc.dequeueOutputBuffer(bi, 10000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { tr = mux.addTrack(enc.outputFormat); mux.start() }
            else if (o >= 0) {
                val ob = enc.getOutputBuffer(o)!!
                if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && bi.size > 0) mux.writeSampleData(tr, ob, bi)
                enc.releaseOutputBuffer(o, false); if (bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true }
        }
        enc.stop(); enc.release(); mux.stop(); mux.release()
    }

    fun mux(audio: File, o: File) {
        val ve = MediaExtractor().apply { setDataSource(c, uri, null) }; val ae = MediaExtractor().apply { setDataSource(audio.path) }
        val vt = (0 until ve.trackCount).first { ve.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        ve.selectTrack(vt); ae.selectTrack(0)
        val m = MediaMuxer(o.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4); val vf = ve.getTrackFormat(vt)
        if (vf.containsKey(MediaFormat.KEY_ROTATION)) m.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
        val vi = m.addTrack(vf); val ai = m.addTrack(ae.getTrackFormat(0)); m.start()
        for ((e, t) in listOf(ve to vi, ae to ai)) {
            val buf = ByteBuffer.allocate(8 shl 20); val bi = MediaCodec.BufferInfo()
            while (true) { val n = e.readSampleData(buf, 0); if (n < 0) break; bi.set(0, n, e.sampleTime, e.sampleFlags); m.writeSampleData(t, buf, bi); e.advance() }
        }
        m.stop(); m.release(); ve.release(); ae.release()
    }

    fun run(): File {
        val hf = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny.en/resolve/main/"
        val gh = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
        listOf(hf + "tiny.en-encoder.int8.onnx", hf + "tiny.en-decoder.int8.onnx", hf + "tiny.en-tokens.txt",
            gh + "asr-models/silero_vad.onnx", gh + "speaker-recongition-models/nemo_en_titanet_small.onnx").forEach { dl(it) }
        prog(5); log("Reading audio...")
        val a = decode(16000)

        log("Detecting speech...")
        val vad = Vad(null, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = m("silero_vad.onnx"), minSilenceDuration = 0.5f, minSpeechDuration = 0.3f, maxSpeechDuration = 25f), sampleRate = 16000))
        val segs = ArrayList<Seg>()
        fun drain() { while (!vad.empty()) { val s = vad.front(); vad.pop(); segs.add(Seg(s.start / 16000f, (s.start + s.samples.size) / 16000f, s.samples)) } }
        var i = 0
        while (i + 512 <= a.size) { val p = i; vad.acceptWaveform(FloatArray(512) { a[p + it] / 32768f }); i += 512; drain() }
        vad.flush(); drain(); vad.release()
        if (segs.isEmpty()) error("No speech found")

        log("Transcribing ${segs.size} segments + identifying speakers...")
        val rec = OfflineRecognizer(null, OfflineRecognizerConfig(featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(whisper = OfflineWhisperModelConfig(encoder = m("tiny.en-encoder.int8.onnx"), decoder = m("tiny.en-decoder.int8.onnx"), language = "en", task = "transcribe"),
                tokens = m("tiny.en-tokens.txt"), numThreads = 2), decodingMethod = "greedy_search"))
        val emb = SpeakerEmbeddingExtractor(null, SpeakerEmbeddingExtractorConfig(model = m("nemo_en_titanet_small.onnx"), numThreads = 2))
        val cents = ArrayList<FloatArray>()
        for ((k, s) in segs.withIndex()) {
            val st = rec.createStream(); st.acceptWaveform(s.x, 16000); rec.decode(st); s.en = rec.getResult(st).text.trim(); st.release()
            val x = if (s.x.size < 16000) FloatArray(16000) { s.x[it % s.x.size] } else s.x
            val es = emb.createStream(); es.acceptWaveform(x, 16000); es.inputFinished()
            var e = emb.compute(es); es.release()
            val nr = sqrt(e.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-6f); e = FloatArray(e.size) { e[it] / nr }
            var best = -1; var bs = -1f
            cents.forEachIndexed { j, cv -> val cn = sqrt(cv.sumOf { (it * it).toDouble() }).toFloat(); var d = 0f; for (q in e.indices) d += e[q] * cv[q]; d /= cn; if (d > bs) { bs = d; best = j } }
            if (best < 0 || (bs < 0.5f && (nSpk == 0 || cents.size < nSpk))) { cents.add(e); best = cents.size - 1 } else for (q in e.indices) cents[best][q] += e[q]
            s.spk = best; prog(15 + 40 * k / segs.size)
        }
        rec.release(); emb.release(); segs.removeAll { it.en.isBlank() }
        val male = cents.indices.map { sp -> f0(segs.filter { it.spk == sp }.maxByOrNull { it.x.size }?.x ?: FloatArray(0)) < 165f }
        male.forEachIndexed { sp, ml -> log("Speaker ${sp + 1}: ${if (ml) "male" else "female"}") }

        log("Translating to Arabic..."); prog(58)
        val tr = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.ENGLISH).setTargetLanguage(TranslateLanguage.ARABIC).build())
        Tasks.await(tr.downloadModelIfNeeded()); segs.forEach { it.ar = Tasks.await(tr.translate(it.en)) }; tr.close()
        File(out, "original.srt").writeText(srt(segs, false)); File(out, "arabic.srt").writeText(srt(segs, true))
        File(out, "original.txt").writeText(segs.joinToString("\n") { it.en }); File(out, "arabic.txt").writeText(segs.joinToString("\n") { it.ar })
        if (!video) { prog(100); return out }

        log("Preparing Arabic voices..."); prog(62)
        val o = decode(24000); val n = o.size
        val st = IntArray(segs.size) { (segs[it].s * 24000).toInt() }; val en = IntArray(segs.size) { (segs[it].e * 24000).toInt() }
        var k = 0; var g = 1f
        for (q in 0 until n) { while (k < segs.size && en[k] < q) k++; val tg = if (k < segs.size && q >= st[k]) level else 1f; g += (tg - g) * 0.002f; o[q] = (o[q] * g).toInt().toShort() }
        val latch = CountDownLatch(1); var lat = CountDownLatch(1)
        val tts = TextToSpeech(c) { latch.countDown() }; latch.await(); tts.language = Locale("ar")
        val vs = (tts.voices ?: emptySet()).filter { it.locale.language == "ar" }.sortedBy { it.isNetworkConnectionRequired }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}; override fun onDone(u: String?) { lat.countDown() }; override fun onError(u: String?) { lat.countDown() } })
        fun synth(t: String, pitch: Float, rate: Float): FloatArray {
            val f = File(c.cacheDir, "t.wav"); f.delete(); lat = CountDownLatch(1); tts.setPitch(pitch); tts.setSpeechRate(rate)
            tts.synthesizeToFile(t, null, f, "u"); lat.await(60, TimeUnit.SECONDS)
            val b = f.readBytes(); if (b.size < 48) return FloatArray(0)
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN); val sr = bb.getInt(24); var p = 12
            while (p + 8 < b.size && String(b, p, 4) != "data") p += 8 + bb.getInt(p + 4)
            p += 8; val cnt = ((b.size - p) / 2).coerceAtLeast(0)
            return rs(FloatArray(cnt) { bb.getShort(p + 2 * it) / 32768f }, sr, 24000)
        }
        for ((j, s) in segs.withIndex()) {
            log("Dubbing ${j + 1}/${segs.size}"); prog(62 + 33 * j / segs.size)
            if (vs.isNotEmpty()) tts.voice = vs[s.spk % vs.size]
            val pitch = (if (male[s.spk]) 0.8f else 1.12f) + (s.spk % 3) * 0.07f
            var w = synth(s.ar, pitch, 1f)
            val target = (if (j + 1 < segs.size) segs[j + 1].s else s.e + 1f) - s.s
            if (w.size / 24000f > target) w = synth(s.ar, pitch, min(w.size / 24000f / target, 2.2f))
            val a0 = st[j]; for (q in w.indices) if (a0 + q < n) o[a0 + q] = (o[a0 + q] + w[q] * 30000f).toInt().coerceIn(-32768, 32767).toShort()
        }
        tts.shutdown()
        log("Encoding video..."); prog(96)
        val m4a = File(c.cacheDir, "mix.m4a"); encode(o, m4a); mux(m4a, File(out, "dubbed.mp4"))
        prog(100); return out
    }
}

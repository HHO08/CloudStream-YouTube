package com.youtube

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** A byte range and media timeline position of one fragmented-MP4 subsegment. */
internal data class MediaFragment(
    val start: Long,
    val length: Long,
    val durationSeconds: Double,
    /** Presentation time in seconds. NaN asks the planner to use cumulative durations. */
    val presentationSeconds: Double = Double.NaN,
) {
    val endSeconds: Double
        get() = presentationSeconds + durationSeconds
}

/** One HLS segment made from whole video and audio fragments. */
internal data class SegmentPlan(
    val video: List<MediaFragment>,
    val audio: List<MediaFragment>,
    val startSeconds: Double,
    val durationSeconds: Double,
)

/** The result of combining two fragmented-MP4 initialization segments. */
internal data class MuxedInit(
    val bytes: ByteArray,
    val audioTrackId: Int,
)

/**
 * ISO-BMFF helpers for joining YouTube's already fragmented video and AAC tracks.
 *
 * No codec is decoded or re-encoded. The video initialization segment keeps its tracks and gains
 * the audio track under a new id. Each output media segment contains whole fragments from both
 * tracks; audio tfhd ids are rewritten to the id in the combined initialization segment.
 */
internal object Mp4Muxer {
    // java.lang.Double.isFinite is not available on every Android API level supported by the app.
    private fun Double.isFiniteCompat(): Boolean = !isNaN() && !isInfinite()

    private data class Box(
        val start: Int,
        val end: Int,
        val header: Int,
        val type: String,
    )

    private data class Sidx(
        val timescale: Long,
        val earliest: Long,
        val firstOffset: Long,
        val references: List<Pair<Long, Long>>,
        val boxEnd: Int,
    )

    private fun type(data: ByteArray, offset: Int): String =
        String(data, offset, 4, StandardCharsets.ISO_8859_1)

    private fun u8(data: ByteArray, offset: Int): Int =
        if (offset < 0 || offset >= data.size) 0 else data[offset].toInt() and 0xff

    private fun u16(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > data.size) return 0
        return ((data[offset].toInt() and 0xff) shl 8) or
            (data[offset + 1].toInt() and 0xff)
    }

    private fun u32(data: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > data.size) return 0
        return ((data[offset].toLong() and 0xff) shl 24) or
            ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or
            (data[offset + 3].toLong() and 0xff)
    }

    private fun u64(data: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 8 > data.size) return -1
        var value = 0L
        repeat(8) { index ->
            value = (value shl 8) or (data[offset + index].toLong() and 0xff)
        }
        return value
    }

    private fun put32(data: ByteArray, offset: Int, value: Int) {
        if (offset < 0 || offset + 4 > data.size) return
        data[offset] = ((value ushr 24) and 0xff).toByte()
        data[offset + 1] = ((value ushr 16) and 0xff).toByte()
        data[offset + 2] = ((value ushr 8) and 0xff).toByte()
        data[offset + 3] = (value and 0xff).toByte()
    }

    private fun boxAt(data: ByteArray, offset: Int, limit: Int): Box? {
        if (offset < 0 || limit > data.size || offset + 8 > limit) return null
        val size32 = u32(data, offset)
        var header = 8
        var size = size32
        when (size32) {
            1L -> {
                if (offset + 16 > limit) return null
                size = u64(data, offset + 8)
                header = 16
            }
            0L -> size = (limit - offset).toLong()
        }
        if (size < header.toLong() || size > (limit - offset).toLong() || size > Int.MAX_VALUE) {
            return null
        }
        return Box(offset, offset + size.toInt(), header, type(data, offset + 4))
    }

    /** Parse a complete sequence of top-level boxes, rejecting truncation and bad sizes. */
    private fun boxes(data: ByteArray, start: Int = 0, end: Int = data.size): List<Box>? {
        if (start < 0 || end > data.size || start > end) return null
        val result = mutableListOf<Box>()
        var offset = start
        while (offset < end) {
            val item = boxAt(data, offset, end) ?: return null
            if (item.end <= offset) return null
            result.add(item)
            offset = item.end
        }
        return result
    }

    private fun topBox(data: ByteArray, wanted: String): Box? =
        boxes(data)?.firstOrNull { it.type == wanted }

    private fun children(parent: Box, data: ByteArray, wanted: String? = null): List<Box>? {
        val result = boxes(data, parent.start + parent.header, parent.end) ?: return null
        return if (wanted == null) result else result.filter { it.type == wanted }
    }

    private fun child(parent: Box, data: ByteArray, wanted: String): Box? =
        children(parent, data, wanted)?.firstOrNull()

    private fun bytes(data: ByteArray, box: Box): ByteArray =
        data.copyOfRange(box.start, box.end)

    private fun box(kind: String, body: ByteArray): ByteArray {
        val size = 8 + body.size
        if (size < 0) return ByteArray(0)
        val out = ByteArrayOutputStream(size)
        out.write((size ushr 24) and 0xff)
        out.write((size ushr 16) and 0xff)
        out.write((size ushr 8) and 0xff)
        out.write(size and 0xff)
        out.write(kind.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    private fun appendBox(parent: ByteArray, child: ByteArray): ByteArray? {
        if (parent.size < 8) return null
        val body = ByteArrayOutputStream(parent.size - 8 + child.size)
        body.write(parent, 8, parent.size - 8)
        body.write(child)
        return box(String(parent, 4, 4, StandardCharsets.ISO_8859_1), body.toByteArray())
    }

    private fun trackId(trak: Box, data: ByteArray): Int? {
        val tkhd = child(trak, data, "tkhd") ?: return null
        val payload = tkhd.start + tkhd.header
        if (payload + 4 > tkhd.end) return null
        val field = when (u8(data, payload)) {
            0 -> payload + 12
            1 -> payload + 20
            else -> return null
        }
        if (field + 4 > tkhd.end) return null
        val id = u32(data, field)
        return if (id in 1..Int.MAX_VALUE.toLong()) id.toInt() else null
    }

    private fun patchTrackId(trak: Box, data: ByteArray, id: Int): ByteArray? {
        val tkhd = child(trak, data, "tkhd") ?: return null
        val payload = tkhd.start + tkhd.header
        if (payload + 4 > tkhd.end) return null
        val field = when (u8(data, payload)) {
            0 -> payload + 12
            1 -> payload + 20
            else -> return null
        }
        if (field + 4 > tkhd.end) return null
        val out = bytes(data, trak)
        put32(out, field - trak.start, id)
        return out
    }

    private fun zeroField(data: ByteArray, offset: Int, width: Int) {
        if (offset < 0 || width <= 0 || offset + width > data.size) return
        for (index in 0 until width) data[offset + index] = 0
    }

    /**
     * A fragmented initialization track must not carry a regular sample index or a finite movie
     * duration. Keep the codec description, but reject non-empty timing tables and clear durations
     * when those optional fields are present. Minimal synthetic traks without mdia are accepted.
     */
    private fun prepareTrack(trakData: ByteArray): ByteArray? {
        val top = boxes(trakData) ?: return null
        if (top.size != 1 || top[0].type != "trak") return null
        val trak = top[0]
        val mdia = child(trak, trakData, "mdia")
        val minf = mdia?.let { child(it, trakData, "minf") }
        val stbl = minf?.let { child(it, trakData, "stbl") }
        if (stbl != null) {
            val tables = children(stbl, trakData) ?: return null
            for (table in tables) {
                val payload = table.start + table.header
                val countOffset = when (table.type) {
                    "stts", "stsc", "stco", "co64", "stss", "ctts", "stsh" -> 4
                    "stsz", "stz2" -> 8
                    else -> -1
                }
                if (countOffset < 0) continue
                if (payload + countOffset + 4 > table.end || u32(trakData, payload + countOffset) != 0L) {
                    return null
                }
            }
        }

        val out = trakData.copyOf()
        child(trak, trakData, "tkhd")?.let { tkhd ->
            val payload = tkhd.start + tkhd.header
            val (relative, width) = when (u8(trakData, payload)) {
                0 -> 20 to 4
                1 -> 28 to 8
                else -> return out
            }
            if (payload + relative + width <= tkhd.end) zeroField(out, payload + relative, width)
        }
        val mdhd = mdia?.let { child(it, trakData, "mdhd") }
        mdhd?.let { box ->
            val payload = box.start + box.header
            val (relative, width) = when (u8(trakData, payload)) {
                0 -> 16 to 4
                1 -> 24 to 8
                else -> return out
            }
            if (payload + relative + width <= box.end) zeroField(out, payload + relative, width)
        }
        return out
    }

    private fun trexTrackId(trex: Box, data: ByteArray): Int? {
        val payload = trex.start + trex.header
        if (payload + 8 > trex.end) return null
        val id = u32(data, payload + 4)
        return if (id in 1..Int.MAX_VALUE.toLong()) id.toInt() else null
    }

    private fun patchTrex(trex: Box, data: ByteArray, oldId: Int, newId: Int): ByteArray? {
        if (trexTrackId(trex, data) != oldId) return null
        val out = bytes(data, trex)
        put32(out, trex.start + trex.header + 4 - trex.start, newId)
        return out
    }

    private fun defaultTrex(id: Int): ByteArray {
        val body = ByteArray(24)
        put32(body, 4, id)
        put32(body, 8, 1)
        return box("trex", body)
    }

    private fun patchMvhd(moov: Box, data: ByteArray, newTrackId: Long): ByteArray? {
        val mvhd = child(moov, data, "mvhd") ?: return null
        val payload = mvhd.start + mvhd.header
        if (payload + 4 > mvhd.end) return null
        val version = u8(data, payload)
        val field = when (version) {
            0 -> payload + 96
            1 -> payload + 108
            else -> return null
        }
        val out = bytes(data, mvhd)
        val (durationField, durationWidth) = when (version) {
            0 -> payload + 16 to 4
            else -> payload + 24 to 8
        }
        if (durationField + durationWidth <= mvhd.end) {
            zeroField(out, durationField - mvhd.start, durationWidth)
        }
        if (field + 4 > mvhd.end) return null
        val oldNext = u32(data, field)
        val next = maxOf(newTrackId, oldNext)
        if (next > Int.MAX_VALUE.toLong()) return null
        put32(out, field - mvhd.start, next.toInt())
        return out
    }

    private fun ftypBody(data: ByteArray, ftyp: Box): ByteArray? {
        val payload = ftyp.start + ftyp.header
        if (payload + 8 > ftyp.end) return null
        val body = data.copyOfRange(payload, ftyp.end)
        return if ((body.size - 8) % 4 == 0) body else null
    }

    /** Keep the video brand and add any brands required by the audio initialization segment. */
    private fun combinedFtyp(
        video: ByteArray,
        videoFtyp: Box,
        audio: ByteArray,
        audioTop: List<Box>,
    ): ByteArray {
        val videoBody = ftypBody(video, videoFtyp) ?: return bytes(video, videoFtyp)
        val audioFtyp = audioTop.firstOrNull { it.type == "ftyp" } ?: return bytes(video, videoFtyp)
        val audioBody = ftypBody(audio, audioFtyp) ?: return bytes(video, videoFtyp)
        val brands = LinkedHashSet<String>()
        for (body in listOf(videoBody, audioBody)) {
            brands.add(type(body, 0))
            var cursor = 8
            while (cursor + 4 <= body.size) {
                brands.add(type(body, cursor))
                cursor += 4
            }
        }
        val body = ByteArrayOutputStream()
        body.write(videoBody, 0, 8)
        for (brand in brands) body.write(brand.toByteArray(StandardCharsets.ISO_8859_1))
        return box("ftyp", body.toByteArray())
    }

    /** Build one initialization segment containing all video tracks and one audio track. */
    fun muxInit(video: ByteArray, audio: ByteArray): MuxedInit? {
        val videoTop = boxes(video) ?: return null
        val audioTop = boxes(audio) ?: return null
        val ftyp = videoTop.firstOrNull { it.type == "ftyp" } ?: return null
        val videoMoov = videoTop.firstOrNull { it.type == "moov" } ?: return null
        val audioMoov = audioTop.firstOrNull { it.type == "moov" } ?: return null
        val videoTracks = children(videoMoov, video, "trak") ?: return null
        val audioTracks = children(audioMoov, audio, "trak") ?: return null
        if (videoTracks.isEmpty() || audioTracks.size != 1) return null
        val videoIds = videoTracks.map { trackId(it, video) ?: return null }
        val oldAudioId = trackId(audioTracks[0], audio) ?: return null
        val audioTrackIdLong = (videoIds.maxOrNull()?.toLong() ?: 0L) + 1L
        if (audioTrackIdLong <= 0L || audioTrackIdLong > Int.MAX_VALUE.toLong()) return null
        val audioTrackId = audioTrackIdLong.toInt()
        if (audioTrackId in videoIds) return null

        val audioTrak = prepareTrack(
            patchTrackId(audioTracks[0], audio, audioTrackId) ?: return null
        ) ?: return null
        val audioMvex = child(audioMoov, audio, "mvex")
        val audioTrex = audioMvex?.let { mvex ->
            children(mvex, audio, "trex")?.firstOrNull { trexTrackId(it, audio) == oldAudioId }
        }?.let { patchTrex(it, audio, oldAudioId, audioTrackId) }
            ?: defaultTrex(audioTrackId)
        val videoMvex = child(videoMoov, video, "mvex")
        val combinedMvex = if (videoMvex != null) {
            appendBox(bytes(video, videoMvex), audioTrex) ?: return null
        } else {
            box("mvex", audioTrex)
        }
        val moovChildren = children(videoMoov, video) ?: return null
        val body = ByteArrayOutputStream(videoMoov.end - videoMoov.start + audioTrak.size + combinedMvex.size)
        for (item in moovChildren) {
            when (item.type) {
                "mvhd" -> body.write(
                    patchMvhd(videoMoov, video, audioTrackIdLong + 1L) ?: return null
                )
                "trak" -> body.write(prepareTrack(bytes(video, item)) ?: return null)
                // mvex is deliberately deferred until after the appended audio trak. HLS fMP4
                // initialization requires mvex to follow the last track box.
                "mvex" -> Unit
                else -> body.write(bytes(video, item))
            }
        }
        body.write(audioTrak)
        body.write(combinedMvex)

        val initFtyp = combinedFtyp(video, ftyp, audio, audioTop)
        val out = ByteArrayOutputStream(initFtyp.size + body.size() + 8)
        out.write(initFtyp)
        out.write(box("moov", body.toByteArray()))
        return MuxedInit(out.toByteArray(), audioTrackId)
    }

    /** Explicit trun offsets are safe to relocate only with default-base-is-moof. */
    private fun canRelocate(traf: Box, data: ByteArray): Boolean {
        val tfhd = child(traf, data, "tfhd") ?: return false
        val tfhdPayload = tfhd.start + tfhd.header
        if (tfhdPayload + 8 > tfhd.end) return false
        val tfhdFlags = (u8(data, tfhdPayload + 1) shl 16) or
            (u8(data, tfhdPayload + 2) shl 8) or u8(data, tfhdPayload + 3)
        val runs = children(traf, data, "trun") ?: return false
        for (run in runs) {
            val payload = run.start + run.header
            if (payload + 8 > run.end) return false
            val flags = (u8(data, payload + 1) shl 16) or
                (u8(data, payload + 2) shl 8) or u8(data, payload + 3)
            if ((flags and 0x000001) != 0 && (tfhdFlags and 0x020000) == 0) return false
        }
        return true
    }

    private fun isMediaFragment(data: ByteArray): Boolean {
        val top = boxes(data) ?: return false
        if (top.none { it.type == "moof" } || top.none { it.type == "mdat" }) return false
        for (moof in top.filter { it.type == "moof" }) {
            val trafs = children(moof, data, "traf") ?: return false
            if (trafs.isEmpty()) return false
            // HLS fMP4 requires a decode timestamp on every track fragment. Also reject absolute
            // sample offsets, which would be corrupted when whole fragments are joined anew.
            if (trafs.any { child(it, data, "tfdt") == null || !canRelocate(it, data) }) return false
        }
        return true
    }

    /** Rewrite every audio traf in a fragment; ambiguous multi-track fragments are rejected. */
    private fun patchMoofTrackIds(fragment: ByteArray, id: Int): ByteArray? {
        if (!isMediaFragment(fragment)) return null
        val out = fragment.copyOf()
        val top = boxes(out) ?: return null
        var found = false
        for (moof in top.filter { it.type == "moof" }) {
            val trafs = children(moof, out, "traf") ?: return null
            if (trafs.size != 1) return null
            val tfhd = child(trafs[0], out, "tfhd") ?: return null
            val payload = tfhd.start + tfhd.header
            if (payload + 8 > tfhd.end) return null
            put32(out, payload + 4, id)
            found = true
        }
        return if (found) out else null
    }

    /** Combine lists of whole fragments without splitting or duplicating any fragment. */
    fun muxSegments(
        video: List<ByteArray>,
        audio: List<ByteArray>,
        audioTrackId: Int,
    ): ByteArray? {
        if (video.isEmpty() && audio.isEmpty()) return null
        val out = ByteArrayOutputStream()
        for (fragment in video) {
            if (!isMediaFragment(fragment)) return null
            out.write(fragment)
        }
        for (fragment in audio) {
            val patched = patchMoofTrackIds(fragment, audioTrackId) ?: return null
            out.write(patched)
        }
        return out.toByteArray()
    }

    /** Combine one video fragment and one audio fragment (kept for small fixtures/callers). */
    fun muxSegment(video: ByteArray, audio: ByteArray, audioTrackId: Int): ByteArray? =
        muxSegments(listOf(video), listOf(audio), audioTrackId)

    /** Patch an audio-only tail fragment when the video track has already ended. */
    fun audioSegment(audio: ByteArray, audioTrackId: Int): ByteArray? =
        patchMoofTrackIds(audio, audioTrackId)

    private fun parseSidx(data: ByteArray): Sidx? {
        val item = topBox(data, "sidx") ?: return null
        val payload = item.start + item.header
        if (payload + 4 > item.end) return null
        val version = u8(data, payload)
        val fixed = when (version) {
            0 -> 24
            1 -> 32
            else -> return null
        }
        if (payload + fixed > item.end) return null
        val timescale = u32(data, payload + 8)
        if (timescale == 0L) return null
        val earliest: Long
        val firstOffset: Long
        val countOffset: Int
        when (version) {
            0 -> {
                earliest = u32(data, payload + 12)
                firstOffset = u32(data, payload + 16)
                countOffset = payload + 22
            }
            else -> {
                earliest = u64(data, payload + 12)
                firstOffset = u64(data, payload + 20)
                countOffset = payload + 30
            }
        }
        if (earliest < 0 || firstOffset < 0) return null
        val count = u16(data, countOffset)
        var cursor = countOffset + 2
        if (count > (item.end - cursor) / 12) return null
        val references = ArrayList<Pair<Long, Long>>(count)
        repeat(count) {
            val word = u32(data, cursor)
            val referenceType = word ushr 31
            val size = word and 0x7fffffffL
            val duration = u32(data, cursor + 4)
            if (referenceType != 0L || size == 0L || duration == 0L) return null
            references.add(size to duration)
            cursor += 12
        }
        return Sidx(timescale, earliest, firstOffset, references, item.end)
    }

    /**
     * Expand the sidx in [indexBytes] into absolute byte ranges and presentation times.
     * [indexStart] is the first byte of the HTTP range used to fetch [indexBytes].
     */
    fun fragments(
        indexBytes: ByteArray,
        indexStart: Long,
        contentLength: Long,
    ): List<MediaFragment>? {
        if (indexStart < 0 || contentLength <= 0) return null
        val index = parseSidx(indexBytes) ?: return null
        val contentStart = indexStart + index.boxEnd
        if (contentStart < indexStart) return null
        var cursor = contentStart + index.firstOffset
        if (cursor < contentStart) return null
        var presentationTicks = index.earliest.toDouble()
        val result = ArrayList<MediaFragment>(index.references.size)
        for ((size, duration) in index.references) {
            val end = cursor + size
            if (end < cursor || end > contentLength || size > Int.MAX_VALUE) return null
            val presentation = presentationTicks / index.timescale.toDouble()
            if (!presentation.isFiniteCompat() || presentation < 0) return null
            result.add(
                MediaFragment(
                    start = cursor,
                    length = size,
                    durationSeconds = duration.toDouble() / index.timescale.toDouble(),
                    presentationSeconds = presentation,
                )
            )
            cursor = end
            presentationTicks += duration.toDouble()
        }
        return result.takeIf { it.isNotEmpty() && it.size <= 20_000 }
    }

    private fun normalized(
        input: List<MediaFragment>,
    ): List<MediaFragment>? {
        if (input.isEmpty()) return emptyList()
        if (input.any { it.length <= 0 || !it.durationSeconds.isFiniteCompat() || it.durationSeconds <= 0 }) {
            return null
        }
        val cumulative = input.all { !it.presentationSeconds.isFiniteCompat() }
        var cursor = 0.0
        val result = input.map { fragment ->
            val presentation = if (cumulative || !fragment.presentationSeconds.isFiniteCompat()) {
                cursor
            } else {
                fragment.presentationSeconds
            }
            if (!presentation.isFiniteCompat() || presentation < 0) return null
            val end = presentation + fragment.durationSeconds
            if (!end.isFiniteCompat()) return null
            cursor = maxOf(cursor, end)
            fragment.copy(presentationSeconds = presentation)
        }.sortedWith(compareBy<MediaFragment> { it.presentationSeconds }.thenBy { it.start })
        for (index in 1 until result.size) {
            val previous = result[index - 1]
            val current = result[index]
            // A small overlap is normal for AAC priming; a real overlap cannot be split safely.
            if (current.presentationSeconds < previous.presentationSeconds - 0.001 ||
                current.presentationSeconds < previous.endSeconds - 0.10
            ) return null
        }
        return result
    }

    private fun endOf(fragment: MediaFragment): Double = fragment.presentationSeconds + fragment.durationSeconds

    private data class VideoGroup(
        val fragments: MutableList<MediaFragment>,
        val endSeconds: Double,
    )

    /**
     * Partition whole fragments into bounded HLS segments.
     *
     * Video fragments define the segment boundaries. Audio fragments are assigned by their
     * presentation start, rather than by extending a boundary to their end. This distinction matters
     * for AAC: a fragment can be a few milliseconds longer than a video fragment, and allowing that
     * difference to extend every boundary eventually puts an entire video in one segment.
     *
     * If a video group has no audio start in it, adjacent groups are joined until audio is present.
     * A single long audio fragment therefore remains together with all video fragments it covers.
     * No fragment is split, duplicated, or silently dropped. Playlist durations follow the video
     * timeline; the original tfdt values remain in the media fragments for track synchronization.
     */
    fun planSegments(
        videoInput: List<MediaFragment>,
        audioInput: List<MediaFragment>,
    ): List<SegmentPlan>? {
        if (videoInput.isEmpty() || audioInput.isEmpty()) return null
        val video = normalized(videoInput) ?: return null
        val audio = normalized(audioInput) ?: return null
        if (video.isEmpty() || audio.isEmpty()) return null

        val groups = mutableListOf<VideoGroup>()
        var currentVideo = mutableListOf<MediaFragment>()
        var currentStart = 0.0
        var currentEnd = 0.0
        for (fragment in video) {
            if (currentVideo.isNotEmpty() &&
                (fragment.presentationSeconds - currentStart >= 4.0 || currentVideo.size >= 8)
            ) {
                groups.add(VideoGroup(currentVideo, currentEnd))
                currentVideo = mutableListOf()
            }
            if (currentVideo.isEmpty()) {
                currentStart = fragment.presentationSeconds
                currentEnd = endOf(fragment)
            } else {
                currentEnd = maxOf(currentEnd, endOf(fragment))
            }
            currentVideo.add(fragment)
        }
        if (currentVideo.isNotEmpty()) groups.add(VideoGroup(currentVideo, currentEnd))
        if (groups.isEmpty()) return null

        val remainingAudio = audio.toMutableList()
        val assignedAudio = groups.map { group ->
            val selected = remainingAudio.filter { it.presentationSeconds < group.endSeconds }
            selected.forEach { remainingAudio.remove(it) }
            selected.toMutableList()
        }.toMutableList()

        // Audio which starts after the last video fragment belongs to the final combined segment;
        // emitting an audio-only tail would violate the single-stream contract.
        if (remainingAudio.isNotEmpty()) assignedAudio[assignedAudio.lastIndex].addAll(remainingAudio)

        val completed = mutableListOf<Pair<MutableList<MediaFragment>, MutableList<MediaFragment>>>()
        var pendingVideo = mutableListOf<MediaFragment>()
        var pendingAudio = mutableListOf<MediaFragment>()
        for (index in groups.indices) {
            pendingVideo.addAll(groups[index].fragments)
            pendingAudio.addAll(assignedAudio[index])
            if (pendingAudio.isNotEmpty()) {
                completed.add(pendingVideo to pendingAudio)
                pendingVideo = mutableListOf()
                pendingAudio = mutableListOf()
            }
        }
        if (pendingVideo.isNotEmpty() || pendingAudio.isNotEmpty()) {
            if (completed.isEmpty()) {
                if (pendingVideo.isEmpty() || pendingAudio.isEmpty()) return null
                completed.add(pendingVideo to pendingAudio)
            } else {
                completed.last().first.addAll(pendingVideo)
                completed.last().second.addAll(pendingAudio)
            }
        }
        if (completed.isEmpty() || completed.any { it.first.isEmpty() || it.second.isEmpty() }) return null

        val plans = mutableListOf<SegmentPlan>()
        for (index in completed.indices) {
            val selectedVideo = completed[index].first.sortedWith(
                compareBy<MediaFragment> { it.presentationSeconds }.thenBy { it.start }
            )
            val selectedAudio = completed[index].second.sortedWith(
                compareBy<MediaFragment> { it.presentationSeconds }.thenBy { it.start }
            )
            val start = selectedVideo.first().presentationSeconds
            val naturalEnd = maxOf(
                selectedVideo.maxOf(::endOf),
                selectedAudio.maxOf(::endOf),
            )
            val nextStart = completed.getOrNull(index + 1)
                ?.first?.minOfOrNull { it.presentationSeconds }
            // Use the next video boundary for all but the last segment. This keeps EXTINF
            // contiguous even when AAC priming makes an audio fragment cross that boundary.
            val end = if (nextStart != null && nextStart > start) nextStart else naturalEnd
            val duration = end - start
            if (!start.isFiniteCompat() || !duration.isFiniteCompat() || duration <= 0) return null
            plans.add(SegmentPlan(selectedVideo, selectedAudio, start, duration))
        }
        return plans.takeIf { it.isNotEmpty() }
    }
}

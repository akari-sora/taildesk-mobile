import AVFoundation
import CoreMedia
import VideoToolbox

final class VideoDecoderPipeline {
    let displayLayer = AVSampleBufferDisplayLayer()
    var onFirstFrameDecoded: (() -> Void)?
    var onFirstFrameDisplayedOnScreen: ((TimeInterval) -> Void)?
    var onHardwareDecodeFailure: (() -> Void)?

    private var formatDesc: CMVideoFormatDescription?
    private var decompressionSession: VTDecompressionSession?
    private var framesDecodedCount: UInt64 = 0
    private var connectStartTime = CACurrentMediaTime()
    private var readyObserver: NSKeyValueObservation?

    init() {
        displayLayer.videoGravity = .resizeAspect
        // 里程碑 B：透過 Apple 官方 isReadyForDisplay 量測真實首幀上屏延遲 (TTFF)
        readyObserver = displayLayer.observe(\.isReadyForDisplay, options: [.new]) { [weak self] layer, _ in
            guard let self = self, layer.isReadyForDisplay else { return }
            let ttff = CACurrentMediaTime() - self.connectStartTime
            self.onFirstFrameDisplayedOnScreen?(ttff)
        }
    }

    func resetClock() {
        connectStartTime = CACurrentMediaTime()
        framesDecodedCount = 0
    }

    /// 接收 Rust FFI 拆好的純 VPS/SPS/PPS body（無起始碼）與 4-byte BE 長度前綴 HVCC/AVCC 幀
    func feedFrame(
        isHevc: Bool,
        vps: UnsafeBufferPointer<UInt8>?,
        sps: UnsafeBufferPointer<UInt8>?,
        pps: UnsafeBufferPointer<UInt8>?,
        hvccPayload: UnsafeBufferPointer<UInt8>,
        pts90kHz: UInt64
    ) {
        // 步驟 1：遇到完整參數集時建立 CMVideoFormatDescription (nalUnitHeaderLength = 4) 與 VTDecompressionSession
        if let sps = sps, let pps = pps, !sps.isEmpty, !pps.isEmpty {
            if isHevc, let vps = vps, !vps.isEmpty {
                configureHevcSession(vps: vps, sps: sps, pps: pps)
            } else if !isHevc {
                configureH264Session(sps: sps, pps: pps)
            }
        }

        guard let fmt = formatDesc, let vtSession = decompressionSession,
              let baseAddr = hvccPayload.baseAddress else { return }

        // 步驟 2：封裝壓縮 HVCC/AVCC 為 CMSampleBuffer 送入 VTDecompressionSession
        var blockBuf: CMBlockBuffer?
        let len = hvccPayload.count
        guard CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: len,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: len,
            flags: 0,
            blockBufferOut: &blockBuf
        ) == kCMBlockBufferNoErr, let block = blockBuf else { return }

        guard CMBlockBufferReplaceDataBytes(
            with: baseAddr,
            blockBuffer: block,
            offsetIntoDestination: 0,
            dataBytes: len
        ) == kCMBlockBufferNoErr else { return }

        var sampleBuf: CMSampleBuffer?
        var sampleSize = len
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMTime(value: CMTimeValue(pts90kHz), timescale: 90_000),
            decodeTimeStamp: .invalid
        )
        guard CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: block,
            formatDescription: fmt,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 1,
            sampleSizeArray: &sampleSize,
            sampleBufferOut: &sampleBuf
        ) == noErr, let compressedSample = sampleBuf else { return }

        var infoFlags = VTDecodeInfoFlags()
        let status = VTDecompressionSessionDecodeFrame(
            vtSession,
            sampleBuffer: compressedSample,
            flags: [._1xRealTimePlayback],
            infoFlagsOut: &infoFlags
        ) { [weak self] decodeStatus, _, imageBuffer, pts, _ in
            guard let self = self else { return }
            guard decodeStatus == noErr, let pixelBuffer = imageBuffer else {
                if isHevc && self.framesDecodedCount == 0 {
                    self.onHardwareDecodeFailure?()
                }
                return
            }
            // 里程碑 A：明確拿到硬解成功回報後才累算 framesDecoded 並送出 "video-ready"
            self.framesDecodedCount += 1
            if self.framesDecodedCount == 1 {
                self.onFirstFrameDecoded?()
            }
            self.enqueueDecodedPixelBuffer(pixelBuffer, pts: pts)
        }

        if status != noErr && isHevc && framesDecodedCount == 0 {
            onHardwareDecodeFailure?()
        }
    }

    private func enqueueDecodedPixelBuffer(_ pixelBuffer: CVImageBuffer, pts: CMTime) {
        var videoFormat: CMVideoFormatDescription?
        guard CMVideoFormatDescriptionCreateForImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescriptionOut: &videoFormat
        ) == noErr, let fmt = videoFormat else { return }

        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: pts, decodeTimeStamp: .invalid)
        var outSample: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescription: fmt,
            sampleTiming: &timing,
            sampleBufferOut: &outSample
        ) == noErr, let sb = outSample else { return }

        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0 {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(
                dict,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
            )
        }
        if displayLayer.status == .failed {
            displayLayer.flush()
        }
        displayLayer.enqueue(sb)
    }

    private func configureHevcSession(vps: UnsafeBufferPointer<UInt8>, sps: UnsafeBufferPointer<UInt8>, pps: UnsafeBufferPointer<UInt8>) {
        guard decompressionSession == nil,
              let p0 = vps.baseAddress, let p1 = sps.baseAddress, let p2 = pps.baseAddress else { return }
        let ptrs: [UnsafePointer<UInt8>] = [p0, p1, p2]
        let sizes: [Int] = [vps.count, sps.count, pps.count]
        var desc: CMFormatDescription?
        let st = ptrs.withUnsafeBufferPointer { pBuf in
            sizes.withUnsafeBufferPointer { sBuf in
                CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: 3,
                    parameterSetPointers: pBuf.baseAddress!,
                    parameterSetSizes: sBuf.baseAddress!,
                    nalUnitHeaderLength: 4,
                    extensions: nil,
                    formatDescriptionOut: &desc
                )
            }
        }
        if st == noErr, let validDesc = desc {
            createVtSession(validDesc)
        } else {
            onHardwareDecodeFailure?()
        }
    }

    private func configureH264Session(sps: UnsafeBufferPointer<UInt8>, pps: UnsafeBufferPointer<UInt8>) {
        guard decompressionSession == nil,
              let p0 = sps.baseAddress, let p1 = pps.baseAddress else { return }
        let ptrs: [UnsafePointer<UInt8>] = [p0, p1]
        let sizes: [Int] = [sps.count, pps.count]
        var desc: CMFormatDescription?
        let st = ptrs.withUnsafeBufferPointer { pBuf in
            sizes.withUnsafeBufferPointer { sBuf in
                CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: 2,
                    parameterSetPointers: pBuf.baseAddress!,
                    parameterSetSizes: sBuf.baseAddress!,
                    nalUnitHeaderLength: 4,
                    formatDescriptionOut: &desc
                )
            }
        }
        if st == noErr, let validDesc = desc {
            createVtSession(validDesc)
        }
    }

    private func createVtSession(_ desc: CMVideoFormatDescription) {
        formatDesc = desc
        let decoderSpec: [CFString: Any] = [
            kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: true
        ]
        let attrs: [CFString: Any] = [
            kCVPixelBufferIOSurfacePropertiesKey: [:] as [String: Any]
        ]
        var session: VTDecompressionSession?
        let st = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: desc,
            decoderSpecification: decoderSpec as CFDictionary,
            imageBufferAttributes: attrs as CFDictionary,
            outputCallback: nil,
            decompressionSessionOut: &session
        )
        if st == noErr, let s = session {
            VTSessionSetProperty(s, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
            decompressionSession = s
        }
    }

    func teardown() {
        if let s = decompressionSession {
            VTDecompressionSessionInvalidate(s)
            decompressionSession = nil
        }
        formatDesc = nil
        displayLayer.flushAndRemoveImage()
    }
}

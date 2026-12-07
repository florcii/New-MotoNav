import Foundation

/// 主题0（原版）地图量化。
/// 移植自安卓已验证的 OriginalMapColors.quantize（weighted median-cut, RGB555）。
/// 旧版 top-frequency-16 量化对高德截图的抗锯齿噪声极敏感：
/// 每个噪声色被映射到“最接近的精确色”，相邻像素在调色板边界反复跳色，
/// RLE 游程被打碎，1200² 包从约 5 万字节膨胀到 56 万+ 字节，
/// 触发 AmapSdkRaster.swift 里 `guard packet.count <= 480000` 被拒 —— 这是“原版主题无地图”的根因。
/// median-cut 把相近颜色划入同一 box（颜色区间），一整段相邻像素同索引，
/// RLE 连贯、包稳定压在上限内（安卓主题0长期正常即为此实现）。
enum MapStyles {

    /// 与安卓 OriginalMapColors.key 一致：ARGB -> RGB555（5-5-5，共 32768 桶）。
    /// 相比旧的 RGB565（绿 6 位），绿色梯度减半，相近色更容易落入同一桶。
    private static func key(_ c: UInt32) -> Int {
        return ((Int(c >> 19) & 31) << 10) | ((Int(c >> 11) & 31) << 5) | (Int(c >> 3) & 31)
    }

    private static func component(_ k: Int, _ axis: Int) -> Int {
        return (k >> (10 - axis * 5)) & 31
    }

    private final class Box {
        var keys: [Int]
        var axis = 0
        var range = -1
        var total = 0

        init(_ keys: [Int], _ hist: [Int]) {
            self.keys = keys
            for a in 0..<3 {
                var lo = 31, hi = 0
                for k in keys {
                    let v = MapStyles.component(k, a)
                    if v < lo { lo = v }
                    if v > hi { hi = v }
                }
                if hi - lo > range { range = hi - lo; axis = a }
            }
            for k in keys { total += hist[k] }
        }

        var score: Double {
            return keys.count > 1 ? Double(range) * sqrt(Double(total)) : -1
        }
    }

    /// 返回 (indices, palette)：indices 为每像素 0..15 调色板索引，palette 为 16 个 RGB565 颜色。
    /// 接口与旧版完全一致，AmapSdkRaster.swift 的调用点无需改动。
    static func original(_ raw: [UInt32]) -> (indices: [UInt8], palette: [Int]) {
        guard !raw.isEmpty else { return ([], Array(repeating: 0, count: 16)) }

        var hist = [Int](repeating: 0, count: 32768)
        for c in raw { hist[key(c)] += 1 }

        var used: [Int] = []
        used.reserveCapacity(4096)
        for k in 0..<32768 where hist[k] != 0 { used.append(k) }

        var boxes: [Box] = [Box(used, hist)]
        while boxes.count < 16 {
            // 取 score 最大的 box 继续切分
            var bestIdx = 0
            var bestScore = -Double.infinity
            for i in boxes.indices {
                let s = boxes[i].score
                if s > bestScore { bestScore = s; bestIdx = i }
            }
            if boxes[bestIdx].keys.count < 2 { break }
            let axis = boxes[bestIdx].axis
            let bestTotal = boxes[bestIdx].total

            let sortedKeys = boxes[bestIdx].keys.sorted { component($0, axis) < component($1, axis) }
            // 沿 axis 在中位数处切开（按像素数累计过半）
            var cumulative = 0
            var cut = 1
            if sortedKeys.count >= 2 {
                for i in 0..<(sortedKeys.count - 1) {
                    cumulative += hist[sortedKeys[i]]
                    cut = i + 1
                    if cumulative >= bestTotal / 2 { break }
                }
            }
            boxes.remove(at: bestIdx)
            boxes.append(Box(Array(sortedKeys[0..<cut]), hist))
            boxes.append(Box(Array(sortedKeys[cut..<sortedKeys.count]), hist))
        }

        var palette = [Int](repeating: 0, count: 16)
        var lookup = [Int](repeating: 0, count: 32768)
        for (i, box) in boxes.enumerated() {
            var r = 0, g = 0, b = 0
            for k in box.keys {
                let count = hist[k]
                r += component(k, 0) * count
                g += component(k, 1) * count
                b += component(k, 2) * count
                lookup[k] = i
            }
            let t = max(1, box.total)
            let rr = (r + t / 2) / t
            let gg = (g + t / 2) / t
            let bb = (b + t / 2) / t
            // RGB555 分量(0..31) -> RGB565：绿色 5 位扩展为 6 位
            palette[i] = (rr << 11) | (((gg << 1) | (gg >> 4)) << 5) | bb
        }
        if boxes.count < 16 {
            for i in boxes.count..<16 { palette[i] = palette[0] }
        }

        var indices = [UInt8]()
        indices.reserveCapacity(raw.count)
        for c in raw { indices.append(UInt8(lookup[key(c)])) }
        return (indices, palette)
    }

    static func minimal(_ raw: [UInt32], size: Int) -> [UInt8] {
        let mask: [UInt8] = raw.map { c in
            let r = Int((c >> 16) & 255), g = Int((c >> 8) & 255), b = Int(c & 255)
            return (r >= 254 && g >= 254 && b >= 254) || (r >= 200 && g >= 125 && g <= 245 && b+25 < g && r >= g && r-b >= 45) ? 1 : 0
        }
        return MapGeo.cleanRaster(mask, w: size, h: size).map { $0 == 1 ? 1 : 0 }
    }
}

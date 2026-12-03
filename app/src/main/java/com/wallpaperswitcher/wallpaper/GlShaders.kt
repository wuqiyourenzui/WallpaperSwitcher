package com.wallpaperswitcher.wallpaper

/**
 * All GLSL programs used by [WallpaperRenderer], split out of the renderer so
 * shader tweaking (FSR1 / Anime4K / FXAA / denoise branches) does not touch
 * the rendering code. Verbatim copies of the previous companion constants.
 */
internal object GlShaders {
        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        /**
         * 重模糊（背景虚化）用的**单方向**高斯：9-tap，权重是 σ≈2 的标准离散
         * 高斯，和 = 1.0（不改变整体亮度）。渲染时跑两遍（水平、垂直），
         * 可分离核等价于一个 9×9 的二维核，但只需 2×9 次采样而不是 81 次。
         *
         * 与 image/video 的 shader 无关：它只负责把画面糊掉，增强/锐化/压暗
         * 仍由 imageProgram 在**模糊后的纹理**上做（所以两者可以叠加）。
         */
        const val BLUR_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            uniform vec2 uStep;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord) * 0.2270270270;
                c += (texture2D(uTexture, vTexCoord + uStep) +
                      texture2D(uTexture, vTexCoord - uStep)) * 0.1945945946;
                c += (texture2D(uTexture, vTexCoord + uStep * 2.0) +
                      texture2D(uTexture, vTexCoord - uStep * 2.0)) * 0.1216216216;
                c += (texture2D(uTexture, vTexCoord + uStep * 3.0) +
                      texture2D(uTexture, vTexCoord - uStep * 3.0)) * 0.0540540541;
                c += (texture2D(uTexture, vTexCoord + uStep * 4.0) +
                      texture2D(uTexture, vTexCoord - uStep * 4.0)) * 0.0162162162;
                gl_FragColor = c;
            }
        """

        /**
         * 图片/视频两个 fragment shader 共用的 GLSL 函数块。
         *
         * 抽取前是两份逐字重复的拷贝（约 300 行 ×2），而且已经出现过数值漂移
         * （去块/锐化系数改一边漏另一边）。这里只放**源码完全一致**的函数：
         * applyDeband / lumaOnlySharpen / lumaSafe / edgeDirectedColor /
         * localContrastColor / cubicWeights / bicubic4 / luma / dist2 / EASU 全套 /
         * Anime4K / RCAS。两侧 main() 仍各自保留（数值档位本来就不同）。
         *
         * 注意：必须声明在 IMAGE_FRAGMENT_SHADER 之前 —— 对象属性按声明顺序
         * 初始化，模板里的 ${SHADER_COMMON} 需要它已经就绪。
         */
        private val SHADER_COMMON = """            vec4 applyDeband(vec4 c) {
                if (uDeband <= 0.0) return c;
                // 交错梯度噪声（interleaved gradient noise）：比 sin-hash 便宜
                // （没有三角函数的量级/精度问题），抖动分布也更均匀。
                float n = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
                return vec4(clamp(c.rgb + (n - 0.5) * uDeband, 0.0, 1.0), c.a);
            }
            // 亮度域增强：放大时**只锐化亮度，色度沿用平滑后的值**。
            //
            // 为什么：色彩边缘（红/蓝/品红）在人眼里最刺眼，低清图放大后
            // RGB 三通道各自被锐化，就会在边缘出现彩边（chroma fringe）。
            // 用 YCoCg 把亮度与色度分开：亮度取锐化结果，色度按 uChromaKeep
            // 向平滑值回收，彩边明显减少，细节不变。
            //   Y  = (R + 2G + B) / 4
            //   Co = (R - B) / 2
            //   Cg = (2G - R - B) / 4      （逆变换见下）
            vec4 lumaOnlySharpen(vec4 sharpened, vec4 smooth, float keep) {
                if (keep <= 0.0) return sharpened;
                float ys = (sharpened.r + 2.0 * sharpened.g + sharpened.b) * 0.25;
                float coS = (sharpened.r - sharpened.b) * 0.5;
                float cgS = (2.0 * sharpened.g - sharpened.r - sharpened.b) * 0.25;
                float co0 = (smooth.r - smooth.b) * 0.5;
                float cg0 = (2.0 * smooth.g - smooth.r - smooth.b) * 0.25;
                // 亮度用锐化后的 Y，色度按 keep 往平滑值回收（只锐亮度、不锐色度）。
                // 这里原来还有一行 y = y0 + (ys - y0)，恒等于 ys，是一行死代码。
                float y = ys;
                float co = mix(coS, co0, keep);
                float cg = mix(cgS, cg0, keep);
                return vec4(
                    clamp(y + co - cg, 0.0, 1.0),
                    clamp(y + cg, 0.0, 1.0),
                    clamp(y - co - cg, 0.0, 1.0),
                    sharpened.a
                );
            }


            float lumaSafe(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            // ===== 方向自适应放大（EDI-lite）=====
            // gx = 左右亮度差、gy = 上下亮度差。差得多的那个方向是"跨边缘"方向，
            // 于是沿**边缘方向**再取两个样、按置信度小幅混入：斜边和文字在 2x 以上
            // 放大时不会被插成阶梯。差值小（平坦区）或与基准差太多（真边缘）时不动手。
            vec4 edgeDirectedColor(vec4 base, vec2 uv, vec2 texel, float amount) {
                if (amount <= 0.0) return base;
                vec2 lo = texel * 0.5;
                vec2 hi = vec2(1.0) - lo;
                float lL = lumaSafe(texture2D(uTexture, clamp(uv - vec2(texel.x, 0.0), lo, hi)).rgb);
                float lR = lumaSafe(texture2D(uTexture, clamp(uv + vec2(texel.x, 0.0), lo, hi)).rgb);
                float lU = lumaSafe(texture2D(uTexture, clamp(uv - vec2(0.0, texel.y), lo, hi)).rgb);
                float lD = lumaSafe(texture2D(uTexture, clamp(uv + vec2(0.0, texel.y), lo, hi)).rgb);
                float gx = abs(lL - lR);
                float gy = abs(lU - lD);
                float hi2 = max(max(gx, gy), 0.0001);
                float confidence = abs(gx - gy) / hi2;
                if (confidence <= 0.05) return base;
                // 左右差更大 → 竖直边缘 → 沿竖直方向取样；反之沿水平方向。
                vec2 along = (gx > gy) ? vec2(0.0, texel.y) : vec2(texel.x, 0.0);
                vec4 a = texture2D(uTexture, clamp(uv - along, lo, hi));
                vec4 b = texture2D(uTexture, clamp(uv + along, lo, hi));
                vec4 avg = (a + b) * 0.5;
                float diff = abs(lumaSafe(avg.rgb) - lumaSafe(base.rgb));
                float k = amount * confidence * (1.0 - smoothstep(0.0, 0.12, diff));
                return vec4(mix(base.rgb, avg.rgb, k), base.a);
            }

            // ===== 亮度掩蔽的局部细节增强 =====
            // 只补细节、**不改亮度**：旧版这里还有一项"往白色抬"的 lift（暗部/中间调
            // 最多抬 4%），实测把整屏平均亮度拉高 9%，观感就是"变亮"而不是"变清楚"。
            // 现在靠 (c - blur) 的高频差来加细节：局部均值为 0，整屏亮度不变。
            vec4 localContrastColor(vec4 c, vec4 blurC, float amount) {
                if (amount <= 0.0) return c;
                float y = lumaSafe(c.rgb);
                float mask = 1.0 - smoothstep(0.60, 0.95, y);
                vec3 detail = (c.rgb - blurC.rgb) * (amount * 0.50 * mask);
                return vec4(clamp(c.rgb + detail, 0.0, 1.0), c.a);
            }

            vec4 cubicWeights(float t) {
                float t2 = t * t;
                float t3 = t2 * t;
                return vec4(
                    -0.5 * t3 + t2 - 0.5 * t,
                     1.5 * t3 - 2.5 * t2 + 1.0,
                    -1.5 * t3 + 2.0 * t2 + 0.5 * t,
                     0.5 * t3 - 0.5 * t2
                );
            }

            // 画质增强: Catmull-Rom bicubic with 4 hardware-bilinear taps. The
            // pair decomposition mirrors WallpaperGeometry.cubicPairs (unit
            // tested); it only runs while a low-res source is magnified, so the
            // default path keeps its original cost.
            vec4 bicubic4(vec2 uv, vec2 texel) {
                vec2 c = uv / texel;
                vec2 i0 = floor(c);
                vec2 t = c - i0;
                vec4 wx = cubicWeights(t.x);
                vec4 wy = cubicWeights(t.y);
                float wAx = wx.x + wx.y;
                float wBx = wx.z + wx.w;
                float wAy = wy.x + wy.y;
                float wBy = wy.z + wy.w;
                float pAx = wAx > 0.0001 ? wx.y / wAx : 0.5;
                float pBx = wBx > 0.0001 ? wx.w / wBx : 0.5;
                float pAy = wAy > 0.0001 ? wy.y / wAy : 0.5;
                float pBy = wBy > 0.0001 ? wy.w / wBy : 0.5;
                vec2 lo = texel * 0.5;
                vec2 hi = vec2(1.0) - lo;
                vec4 acc = vec4(0.0);
                acc += (wAx * wAy) * texture2D(uTexture, clamp(vec2(i0.x - 1.0 + pAx, i0.y - 1.0 + pAy) * texel, lo, hi));
                acc += (wBx * wAy) * texture2D(uTexture, clamp(vec2(i0.x + 1.0 + pBx, i0.y - 1.0 + pAy) * texel, lo, hi));
                acc += (wAx * wBy) * texture2D(uTexture, clamp(vec2(i0.x - 1.0 + pAx, i0.y + 1.0 + pBy) * texel, lo, hi));
                acc += (wBx * wBy) * texture2D(uTexture, clamp(vec2(i0.x + 1.0 + pBx, i0.y + 1.0 + pBy) * texel, lo, hi));
                return acc;
            }

            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
            float dist2(vec3 a, vec3 b) { vec3 d = a - b; return dot(d, d); }

            // ===== 画质增强的放大算法（只在 uEnhanceMode > 0 时使用）=====
            //
            // FSR1 EASU: port of AMD FidelityFX FSR 1.0 [EASU] (MIT). The
            // reference gathers 2x2 quads with textureGather; the same 12
            // texels are addressed directly here, so it runs in the existing
            // GLES2 single pass. [RCAS] below is the single-pass adaptation.
            //
            // Anime4K: single-pass port of "Upscale: Original x2" from
            // bloc97/Anime4K v4 (MIT): luma sobel -> polynomial refinement
            // value -> blend along the gradient direction.
            float easuLuma(vec4 c) { return c.b * 0.5 + (c.r * 0.5 + c.g); }

            void easuSet(inout vec2 dir, inout float len, float w,
                         float lA, float lB, float lC, float lD, float lE) {
                float lenX = max(abs(lD - lC), abs(lC - lB));
                lenX = 1.0 / max(lenX, 1.0 / 32768.0);
                float dirX = lD - lB;
                dir.x += dirX * w;
                lenX = clamp(abs(dirX) * lenX, 0.0, 1.0);
                len += lenX * lenX * w;
                float lenY = max(abs(lE - lC), abs(lC - lA));
                lenY = 1.0 / max(lenY, 1.0 / 32768.0);
                float dirY = lE - lA;
                dir.y += dirY * w;
                lenY = clamp(abs(dirY) * lenY, 0.0, 1.0);
                len += lenY * lenY * w;
            }

            void easuTap(inout vec3 aC, inout float aW, vec2 off, vec2 dir, vec2 len,
                         float lob, float clp, vec3 c) {
                vec2 v = vec2(off.x * dir.x + off.y * dir.y,
                              off.x * (-dir.y) + off.y * dir.x);
                v *= len;
                float d2 = min(dot(v, v), clp);
                float wB = (2.0 / 5.0) * d2 - 1.0;
                float wA = lob * d2 - 1.0;
                wB *= wB;
                wA *= wA;
                wB = (25.0 / 16.0) * wB - (25.0 / 16.0 - 1.0);
                float w = wB * wA;
                aC += c * w;
                aW += w;
            }

            vec4 easuSample(vec2 uv, vec2 texel, vec2 scale) {
                vec2 ip = uv / (texel * max(scale, vec2(0.0001)));
                vec2 pp = ip * scale + (0.5 * scale - 0.5);
                vec2 fp = floor(pp);
                pp -= fp;
                vec2 slo = texel * 0.5;
                vec2 shi = vec2(1.0) - slo;
                // 12-tap kernel:  b c / e f g h / i j k l / n o.
                vec4 tB = texture2D(uTexture, clamp((fp + vec2( 0.0, -1.0)) * texel, slo, shi));
                vec4 tC = texture2D(uTexture, clamp((fp + vec2( 1.0, -1.0)) * texel, slo, shi));
                vec4 tE = texture2D(uTexture, clamp((fp + vec2(-1.0,  0.0)) * texel, slo, shi));
                vec4 tF = texture2D(uTexture, clamp(fp * texel, slo, shi));
                vec4 tG = texture2D(uTexture, clamp((fp + vec2( 1.0,  0.0)) * texel, slo, shi));
                vec4 tH = texture2D(uTexture, clamp((fp + vec2( 2.0,  0.0)) * texel, slo, shi));
                vec4 tI = texture2D(uTexture, clamp((fp + vec2(-1.0,  1.0)) * texel, slo, shi));
                vec4 tJ = texture2D(uTexture, clamp((fp + vec2( 0.0,  1.0)) * texel, slo, shi));
                vec4 tK = texture2D(uTexture, clamp((fp + vec2( 1.0,  1.0)) * texel, slo, shi));
                vec4 tL = texture2D(uTexture, clamp((fp + vec2( 2.0,  1.0)) * texel, slo, shi));
                vec4 tN = texture2D(uTexture, clamp((fp + vec2( 0.0,  2.0)) * texel, slo, shi));
                vec4 tO = texture2D(uTexture, clamp((fp + vec2( 1.0,  2.0)) * texel, slo, shi));
                float bL = easuLuma(tB); float cL = easuLuma(tC);
                float eL = easuLuma(tE); float fL = easuLuma(tF);
                float gL = easuLuma(tG); float hL = easuLuma(tH);
                float iL = easuLuma(tI); float jL = easuLuma(tJ);
                float kL = easuLuma(tK); float lL = easuLuma(tL);
                float nL = easuLuma(tN); float oL = easuLuma(tO);
                vec2 dir = vec2(0.0);
                float len = 0.0;
                easuSet(dir, len, (1.0 - pp.x) * (1.0 - pp.y), bL, eL, fL, gL, jL);
                easuSet(dir, len, pp.x * (1.0 - pp.y), cL, fL, gL, hL, kL);
                easuSet(dir, len, (1.0 - pp.x) * pp.y, fL, iL, jL, kL, nL);
                easuSet(dir, len, pp.x * pp.y, gL, jL, kL, lL, oL);
                float dirR = dot(dir, dir);
                if (dirR < (1.0 / 32768.0)) {
                    dir = vec2(1.0, 0.0);
                } else {
                    dir *= inversesqrt(dirR);
                }
                len *= 0.5;
                len *= len;
                float stretch = dot(dir, dir) *
                    (1.0 / max(max(abs(dir.x), abs(dir.y)), 0.0001));
                vec2 len2 = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
                float lob = 0.5 + ((1.0 / 4.0 - 0.04) - 0.5) * len;
                float clp = 1.0 / max(lob, 0.0001);
                vec3 min4 = min(min(tF.rgb, tG.rgb), min(tJ.rgb, tK.rgb));
                vec3 max4 = max(max(tF.rgb, tG.rgb), max(tJ.rgb, tK.rgb));
                vec3 aC = vec3(0.0);
                float aW = 0.0;
                easuTap(aC, aW, vec2( 0.0, -1.0) - pp, dir, len2, lob, clp, tB.rgb);
                easuTap(aC, aW, vec2( 1.0, -1.0) - pp, dir, len2, lob, clp, tC.rgb);
                easuTap(aC, aW, vec2(-1.0,  1.0) - pp, dir, len2, lob, clp, tI.rgb);
                easuTap(aC, aW, vec2( 0.0,  1.0) - pp, dir, len2, lob, clp, tJ.rgb);
                easuTap(aC, aW, vec2( 0.0,  0.0) - pp, dir, len2, lob, clp, tF.rgb);
                easuTap(aC, aW, vec2(-1.0,  0.0) - pp, dir, len2, lob, clp, tE.rgb);
                easuTap(aC, aW, vec2( 1.0,  1.0) - pp, dir, len2, lob, clp, tK.rgb);
                easuTap(aC, aW, vec2( 2.0,  1.0) - pp, dir, len2, lob, clp, tL.rgb);
                easuTap(aC, aW, vec2( 2.0,  0.0) - pp, dir, len2, lob, clp, tH.rgb);
                easuTap(aC, aW, vec2( 1.0,  0.0) - pp, dir, len2, lob, clp, tG.rgb);
                easuTap(aC, aW, vec2( 1.0,  2.0) - pp, dir, len2, lob, clp, tO.rgb);
                easuTap(aC, aW, vec2( 0.0,  2.0) - pp, dir, len2, lob, clp, tN.rgb);
                vec3 pix = min(max4, max(min4, aC / max(aW, 0.0001)));
                return vec4(pix, tF.a);
            }

            float animePoly(float x) {
                return 11.68129591 * x * x * x * x * x
                     - 42.46906057 * x * x * x * x
                     + 60.28286266 * x * x * x
                     - 41.84451327 * x * x
                     + 14.05517353 * x
                     - 1.08152193;
            }

            vec4 anime4kSample(vec2 uv, vec2 texel) {
                vec2 slo = texel * 0.5;
                vec2 shi = vec2(1.0) - slo;
                float tl = easuLuma(texture2D(uTexture, clamp(uv + vec2(-texel.x, -texel.y), slo, shi)));
                float tt = easuLuma(texture2D(uTexture, clamp(uv + vec2( 0.0, -texel.y), slo, shi)));
                float tr = easuLuma(texture2D(uTexture, clamp(uv + vec2( texel.x, -texel.y), slo, shi)));
                float ll = easuLuma(texture2D(uTexture, clamp(uv + vec2(-texel.x,  0.0), slo, shi)));
                float rr = easuLuma(texture2D(uTexture, clamp(uv + vec2( texel.x,  0.0), slo, shi)));
                float bl = easuLuma(texture2D(uTexture, clamp(uv + vec2(-texel.x,  texel.y), slo, shi)));
                float bb = easuLuma(texture2D(uTexture, clamp(uv + vec2( 0.0,  texel.y), slo, shi)));
                float br = easuLuma(texture2D(uTexture, clamp(uv + vec2( texel.x,  texel.y), slo, shi)));
                float xg = (tr - tl) + 2.0 * (rr - ll) + (br - bl);
                float yg = (tl + 2.0 * tt + tr) - (bl + 2.0 * bb + br);
                float norm = clamp(sqrt(xg * xg + yg * yg), 0.0, 1.0);
                float dval = clamp(animePoly(norm) * 0.5, 0.0, 1.0);
                // The reference blends onto the BILINEAR-upscaled frame (its
                // pass outputs at 2x). Blending onto Catmull-Rom instead was
                // one of the two reasons this mode looked over-sharp with heavy
                // jaggies.
                vec4 base = texture2D(uTexture, uv);
                if (dval < 0.1 || norm <= 0.001) return base;
                // Reference: one OUTPUT pixel; at its 2x output that is half a
                // source texel. Shifting a whole source texel (the old value)
                // doubled the edge push and aliased.
                vec2 blendStep = texel * 0.5;
                vec4 xval = texture2D(uTexture,
                    clamp(uv + vec2(-sign(xg) * blendStep.x, 0.0), slo, shi));
                vec4 yval = texture2D(uTexture,
                    clamp(uv + vec2(0.0, -sign(yg) * blendStep.y), slo, shi));
                float ratio = abs(xg) / (abs(xg) + abs(yg) + 0.0001);
                vec4 avg = ratio * xval + (1.0 - ratio) * yval;
                return avg * dval + base * (1.0 - dval);
            }

            vec3 rcasFilter(vec3 e, vec3 b, vec3 d, vec3 f, vec3 h, float sharpness) {
                float bL = easuLuma(vec4(b, 1.0));
                float dL = easuLuma(vec4(d, 1.0));
                float eL = easuLuma(vec4(e, 1.0));
                float fL = easuLuma(vec4(f, 1.0));
                float hL = easuLuma(vec4(h, 1.0));
                float mxL = max(max(bL, dL), max(fL, hL));
                float mnL = min(min(bL, dL), min(fL, hL));
                float nz = 0.25 * (bL + dL + fL + hL) - eL;
                nz = clamp(abs(nz) / max(mxL - mnL, 0.0001), 0.0, 1.0);
                nz = 1.0 - 0.5 * nz;
                vec3 mn4 = min(min(b, d), min(f, h));
                vec3 mx4 = max(max(b, d), max(f, h));
                vec3 hitMin = min(mn4, e) / (4.0 * max(mx4, 0.0001) + 0.0001);
                vec3 hitMax = (vec3(1.0) - max(mx4, e)) /
                              (4.0 * mn4 - 4.0 + 0.0001);
                vec3 lobe = max(-hitMin, hitMax);
                float lobeS = max(-0.1875,
                    min(max(max(lobe.r, lobe.g), lobe.b), 0.0)) * sharpness;
                // FSR_RCAS_DENOISE: scale the lobe by the noise detector.
                lobeS *= nz;
                float rcpL = 1.0 / (4.0 * lobeS + 1.0);
                return (lobeS * (b + d + f + h) + e) * rcpL;
            }"""

        val IMAGE_FRAGMENT_SHADER = """
            // 画质增强 needs highp: the bicubic weights are the FRACTION of a
            // texel coordinate that reaches a few thousand, and mediump (often
            // fp16 on mobile) quantises that fraction away - which showed up as
            // heavy aliasing/jaggies. Falls back to mediump only on the rare
            // GLES2 device without highp (the program then still compiles).
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            varying highp vec2 vTexCoord;
            #else
            precision mediump float;
            varying mediump vec2 vTexCoord;
            #endif
            uniform float uDeband;
            uniform float uChromaKeep;
            uniform float uEdgeDirected;
            uniform float uLocalContrast;
            uniform sampler2D uTexture;
            uniform vec2 uTexelSize;
            uniform vec2 uSrcTexel;
            uniform float uSharp;
            uniform float uEnhance;
            uniform float uDenoise;
            uniform float uEnhanceMode;
            uniform vec2 uEasuScale;
            uniform float uAlpha;
            uniform float uBlur;
            uniform vec2 uBlurStep;

            // 色带抑制：8bit 量化在暗部/天空渐变上会出现断层。这里加一个
            // 位置决定的极轻抖动（幅度 = 1 个量化步长），uDeband = 0 时原样返回。
${SHADER_COMMON}            // 柔化（图片壁纸的「模糊」）：9-tap 高斯近似。
            // 权重和 = 0.25 + 4*0.125 + 4*0.0625 = 1.0，不会改变整体亮度；
            // stepPx 由 CPU 侧按「1 屏幕像素的 UV × 半径」预乘好，省掉每帧除法。
            vec4 blurSample(vec4 center, vec2 uv, vec2 stepPx) {
                vec4 b = center * 0.25;
                b += (texture2D(uTexture, uv + vec2(stepPx.x, 0.0)) +
                      texture2D(uTexture, uv - vec2(stepPx.x, 0.0)) +
                      texture2D(uTexture, uv + vec2(0.0, stepPx.y)) +
                      texture2D(uTexture, uv - vec2(0.0, stepPx.y))) * 0.125;
                b += (texture2D(uTexture, uv + stepPx) +
                      texture2D(uTexture, uv - stepPx) +
                      texture2D(uTexture, uv + vec2(stepPx.x, -stepPx.y)) +
                      texture2D(uTexture, uv + vec2(-stepPx.x, stepPx.y))) * 0.0625;
                return b;
            }

            void main() {
                // 模糊开启时跳过超分采样分支：单 pass 做不到「先模糊再按源纹素做
                // EASU/Anime4K 采样」，模糊后的像素仍可走下面的经典锐化（用户选的
                // “允许叠加”）。
                if (uEnhance > 0.001 && uBlur <= 0.001) {
                    vec4 e;
                    if (uEnhanceMode > 1.5) {
                        e = anime4kSample(vTexCoord, uSrcTexel);
                    } else if (uEnhanceMode > 0.5) {
                        e = easuSample(vTexCoord, uSrcTexel, uEasuScale);
                    } else {
                        e = bicubic4(vTexCoord, uSrcTexel);
                    }
                    // Anti-aliasing at SOURCE resolution: at 3-4x magnification
                    // the source's own stair-steps are what gets enlarged, so a
                    // small cross-blur of the neighbouring source texels smooths
                    // diagonal edges. The blend grows with uEnhance and stays
                    // negligible below ~2x.
                    vec2 slo = uSrcTexel * 0.5;
                    vec2 shi = vec2(1.0) - slo;
                    vec4 s0 = texture2D(uTexture, clamp(vTexCoord + vec2(-uSrcTexel.x, 0.0), slo, shi));
                    vec4 s1 = texture2D(uTexture, clamp(vTexCoord + vec2(uSrcTexel.x, 0.0), slo, shi));
                    vec4 s2 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, -uSrcTexel.y), slo, shi));
                    vec4 s3 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, uSrcTexel.y), slo, shi));
                    vec4 blur = (s0 + s1 + s2 + s3) * 0.25;
                    vec4 t0 = texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0));
                    vec4 t1 = texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0));
                    vec4 t2 = texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y));
                    vec4 t3 = texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y));
                    // 降噪分支: colour-distance weighted neighbour average. The
                    // strength comes from the CPU-side quality probe (images)
                    // or a magnification-scaled fixed value (video); near an
                    // edge the far side's weight collapses, so edges stay put.
                    // uDenoise = 0（干净源/1:1 档）时整段跳过：省 4 次除法 + 点积。
                    if (uDenoise > 0.001) {
                        float w0 = 1.0 / (1.0 + 60.0 * dist2(s0.rgb, e.rgb));
                        float w1 = 1.0 / (1.0 + 60.0 * dist2(s1.rgb, e.rgb));
                        float w2 = 1.0 / (1.0 + 60.0 * dist2(s2.rgb, e.rgb));
                        float w3 = 1.0 / (1.0 + 60.0 * dist2(s3.rgb, e.rgb));
                        vec4 den = (e + s0 * w0 + s1 * w1 + s2 * w2 + s3 * w3) /
                                   (1.0 + w0 + w1 + w2 + w3);
                        e = mix(e, den, uDenoise);
                    }
                    // 方向自适应放大 + 亮度掩蔽局部对比（都随放大档位走）
                    e = edgeDirectedColor(e, vTexCoord, uSrcTexel, uEdgeDirected);
                    e = localContrastColor(e, blur, uLocalContrast);
                    // A light source-space smoothing, then FXAA-lite: find the
                    // edge direction from the screen-pixel luma neighbours and
                    // blend ALONG the edge - this is what removes magnified
                    // stair-steps without blurring the edge itself.
                    e = mix(e, (e + blur) * 0.5, 0.02 * uEnhance);
                    // 细节增强（源像素尺度）: the fine sharpening below works at
                    // ONE SCREEN pixel - at 4-5x magnification that is only
                    // 0.2-0.25 of a source texel, so it cannot fight the blur
                    // that upscaling produces. This unsharp uses the 1-source-
                    // texel neighbourhood (s0..s3) instead, pulling the
                    // transitions BETWEEN source pixels apart again.
                    float detailAmount = 0.60 * uEnhance;
                    if (uEnhanceMode > 1.5) detailAmount *= 0.75;
                    e.rgb = clamp(e.rgb + (e.rgb - blur.rgb) * detailAmount, 0.0, 1.0);
                    // 第二尺度：2 个源纹素半径的局部对比（"通透感"）。高倍率下
                    // 人眼对中频对比最敏感，这一层比 1 纹素的细部 unsharp 更显眼。
                    vec2 wide2 = uSrcTexel * 2.0;
                    vec4 c0 = texture2D(uTexture, clamp(vTexCoord + vec2(-wide2.x, 0.0), slo, shi));
                    vec4 c1 = texture2D(uTexture, clamp(vTexCoord + vec2(wide2.x, 0.0), slo, shi));
                    vec4 c2 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, -wide2.y), slo, shi));
                    vec4 c3 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, wide2.y), slo, shi));
                    vec4 wideAvg = (c0 + c1 + c2 + c3) * 0.25;
                    float wideAmount = 0.25 * uEnhance;
                    if (uEnhanceMode > 1.5) wideAmount *= 0.75;
                    e.rgb = clamp(e.rgb + (e.rgb - wideAvg.rgb) * wideAmount, 0.0, 1.0);
                    float lM = luma(e.rgb);
                    float lW = luma(t0.rgb);
                    float lE = luma(t1.rgb);
                    float lN = luma(t2.rgb);
                    float lS = luma(t3.rgb);
                    float lMin = min(min(lN, lS), min(min(lW, lE), lM));
                    float lMax = max(max(lN, lS), max(max(lW, lE), lM));
                    float lContrast = lMax - lMin;
                    if (lContrast > 0.05) {
                        vec4 along = (abs(lE - lW) > abs(lS - lN))
                            ? (t2 + t3) * 0.5
                            : (t0 + t1) * 0.5;
                        // Anime4K pushes edges itself; give the edge smoothing
                        // more weight there so its stair-steps get flattened.
                        float aaBoost = uEnhanceMode > 1.5 ? 1.6 : 1.0;
                        // 原来是 0.6：在"最需要清晰度"的高对比边缘上把 60% 的像素
                        // 混成沿边均值，等于先糊一遍再锐化，锐化收不回来。压到 0.15
                        // 只保留去锯齿的那部分。
                        e = mix(e, along,
                            min(0.15, (0.08 + 0.16 * lContrast) * aaBoost) * uEnhance);
                    }
                    if (uSharp <= 0.001) {
                        gl_FragColor = applyDeband(clamp(vec4(e.rgb, uAlpha), 0.0, 1.0));
                        return;
                    }
                    if (uEnhanceMode > 0.5 && uEnhanceMode < 1.5) {
                        // FSR1: RCAS replaces the generic unsharp (single-pass
                        // adaptation of the reference's second pass).
                        vec3 rcas = rcasFilter(
                            e.rgb, t2.rgb, t0.rgb, t1.rgb, t3.rgb,
                            clamp(uSharp * 2.5, 0.0, 1.0));
                        gl_FragColor = applyDeband(clamp(lumaOnlySharpen(vec4(rcas, uAlpha), e, uChromaKeep), 0.0, 1.0));
                        return;
                    }
                    // Contrast-adaptive sharpening (RCAS-style): high-contrast
                    // edges - exactly where over-sharpening reads as jaggies and
                    // halos - get 40% of the clarity amount, flat areas keep it.
                    // The cap guarantees the enhanced path is never sharper than
                    // the normal one.
                    float eL = dot(e.rgb, vec3(0.299, 0.587, 0.114));
                    float a0 = dot(t0.rgb, vec3(0.299, 0.587, 0.114));
                    float a1 = dot(t1.rgb, vec3(0.299, 0.587, 0.114));
                    float a2 = dot(t2.rgb, vec3(0.299, 0.587, 0.114));
                    float a3 = dot(t3.rgb, vec3(0.299, 0.587, 0.114));
                    float mn = min(min(min(a0, a1), min(a2, a3)), eL);
                    float mx = max(max(max(a0, a1), max(a2, a3)), eL);
                    float amp = sqrt(clamp(mn / max(mx, 0.0001), 0.0, 1.0));
                    // 高倍放大（360p -> 3.2K 这类 4~5x）只用放大算法会显得"平"，
                    // 细节增强要随放大倍数加强；同时把上限从 0.6 提到 0.95。
                    float enhSharp = uSharp * (1.0 + 0.7 * uEnhance);
                    float sharpCap =
                        mix(0.6, 0.95, clamp((uEnhance - 0.5) / 0.5, 0.0, 1.0));
                    // Anime4K already enhances edges; halve the generic sharpening
                    // on top of it so the mode stops looking over-sharp.
                    float sharpScale = uEnhanceMode > 1.5 ? 0.5 : 1.0;
                    float esharp = min(enhSharp * (0.55 + 0.45 * amp), sharpCap) * sharpScale;
                    if (esharp <= 0.001) {
                        gl_FragColor = applyDeband(clamp(vec4(e.rgb, uAlpha), 0.0, 1.0));
                        return;
                    }
                    vec4 es = e * (1.0 + 4.0 * esharp)
                           - (t0 + t1 + t2 + t3) * esharp;
                    gl_FragColor = applyDeband(clamp(lumaOnlySharpen(vec4(es.rgb, uAlpha), e, uChromaKeep), 0.0, 1.0));
                    return;
                }
                // Mild unsharp mask. uSharp == 0.0 keeps the original pixel
                // exactly (used for downscaled/native media and the black
                // background). The early return also skips the 4 neighbor
                // fetches, so normal/high-res wallpapers cost exactly the
                // same GPU bandwidth as before sharpening was added.
                vec4 c = texture2D(uTexture, vTexCoord);
                if (uBlur > 0.001) {
                    c = blurSample(c, vTexCoord, uBlurStep);
                }
                if (uSharp <= 0.001) {
                    gl_FragColor = applyDeband(vec4(c.rgb, uAlpha));
                    return;
                }
                vec4 nA = texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0));
                vec4 nB = texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0));
                vec4 nC = texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y));
                vec4 nD = texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y));
                // 1:1 档现在也会锐化（见 EnhanceTuning.NATIVE_SHARPNESS）：照片里既有
                // 抖动/压缩噪点，也有文字线稿那种高对比边，所以两边都收一点：
                //  - 平坦区（lc 很小）只给 55%：那里的"高频"是噪声，不是细节；
                //  - 修正量按局部跨度设上限（0.35*lc + 0.02）：强边上不会出现固定白边。
                float l0 = dot(nA.rgb, vec3(0.299, 0.587, 0.114));
                float l1 = dot(nB.rgb, vec3(0.299, 0.587, 0.114));
                float l2 = dot(nC.rgb, vec3(0.299, 0.587, 0.114));
                float l3 = dot(nD.rgb, vec3(0.299, 0.587, 0.114));
                float lc = max(max(l0, l1), max(l2, l3)) - min(min(l0, l1), min(l2, l3));
                float k = uSharp * mix(0.55, 1.0, smoothstep(0.010, 0.06, lc));
                vec3 delta = (c.rgb * 4.0 - (nA.rgb + nB.rgb + nC.rgb + nD.rgb)) * k;
                float lim = 0.35 * lc + 0.02;
                delta = clamp(delta, vec3(-lim), vec3(lim));
                // 只锐亮度：色度按 uChromaKeep 向原值回收，彩边比逐通道锐化淡得多
                // （经典分支历史上从没消费过 uChromaKeep，因为以前 uSharp>0 时
                // 一定走增强分支；1:1 档让它第一次真的用上）。
                vec4 sharpened = vec4(clamp(c.rgb + delta, 0.0, 1.0), uAlpha);
                gl_FragColor = applyDeband(lumaOnlySharpen(sharpened, c, uChromaKeep));
            }
        """

        val VIDEO_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            varying highp vec2 vTexCoord;
            #else
            precision mediump float;
            varying mediump vec2 vTexCoord;
            #endif
            uniform float uDeband;
            uniform float uChromaKeep;
            uniform float uEdgeDirected;
            uniform float uLocalContrast;
            uniform samplerExternalOES uTexture;
            uniform vec2 uTexelSize;
            uniform vec2 uSrcTexel;
            uniform float uSharp;
            uniform float uEnhance;

            uniform float uDenoise;
            uniform float uHaloGuard;
            uniform float uEnhanceMode;
            uniform float uDeblock;
            uniform float uTonemapMode;
            uniform vec2 uEasuScale;

            // 色带抑制：8bit 量化在暗部/天空渐变上会出现断层。这里加一个
            // 位置决定的极轻抖动（幅度 = 1 个量化步长），uDeband = 0 时原样返回。
${SHADER_COMMON}            // ===== 去块效应（deblocking）=====
            // 低码率 H.264 的"马赛克边"出现在 8x8 的块边界上。这里只在**块边界那一列/行**
            // 做一次很轻的定向平滑：差值小才混合（真边缘不动），块内部完全不动。
            vec4 deblockColor(vec4 base, vec2 uv, vec2 srcTexel, vec2 blockSize, float strength) {
                if (strength <= 0.0) return base;
                vec2 idx = uv / max(srcTexel, vec2(0.000001));
                vec2 m = mod(idx, blockSize);
                // 距离最近的块边界的归一化距离（0 = 正好在边界上）
                vec2 distEdge = min(m, blockSize - m);
                float nearX = step(distEdge.x, 1.0);
                float nearY = step(distEdge.y, 1.0);
                if (nearX <= 0.0 && nearY <= 0.0) return base;
                // out 是 GLSL 保留字：严格驱动直接报 "unexpected OUT"，
                // 整个视频着色器编译失败（本机日志 0:120 'out' : Syntax error）。
                vec4 res = base;
                if (nearX > 0.0) {
                    vec2 s = vec2(srcTexel.x, 0.0);
                    vec4 l = texture2D(uTexture, uv - s);
                    vec4 r = texture2D(uTexture, uv + s);
                    vec3 avg = (l.rgb + r.rgb) * 0.5;
                    // 只在"两侧差别不大"时平滑：真边缘（差别大）保持锐利。
                    float d = abs(dot(l.rgb - r.rgb, vec3(0.299, 0.587, 0.114)));
                    float w = strength * (1.0 - smoothstep(0.0, 0.08, d));
                    res.rgb = mix(res.rgb, avg, w);
                }
                if (nearY > 0.0) {
                    vec2 s = vec2(0.0, srcTexel.y);
                    vec4 u2 = texture2D(uTexture, uv - s);
                    vec4 d2 = texture2D(uTexture, uv + s);
                    vec3 avg = (u2.rgb + d2.rgb) * 0.5;
                    float d = abs(dot(u2.rgb - d2.rgb, vec3(0.299, 0.587, 0.114)));
                    float w = strength * (1.0 - smoothstep(0.0, 0.08, d));
                    res.rgb = mix(res.rgb, avg, w);
                }
                return res;
            }

            // ===== HDR -> SDR tonemap =====
            // 只有当**解码器输出**确实是 PQ/HLG（见 VideoColor.shouldTonemap）时才启用：
            // 否则会把已经被解码器转成 SDR 的画面再压暗一次。
            vec3 pqToLinear(vec3 pq) {
                const float m1 = 0.1593017578125;
                const float m2 = 78.84375;
                const float c1 = 0.8359375;
                const float c2 = 18.8515625;
                const float c3 = 18.6875;
                vec3 p = pow(max(pq, vec3(0.0)), vec3(1.0 / m2));
                vec3 num = max(p - c1, vec3(0.0));
                vec3 den = max(c2 - c3 * p, vec3(0.00001));
                return pow(num / den, vec3(1.0 / m1));
            }

            vec3 hlgToLinear(vec3 hlg) {
                const float a = 0.17883277;
                const float b = 0.28466892;
                const float c = 0.55991073;
                vec3 x = max(hlg, vec3(0.0));
                vec3 lo = (x * x) / 3.0;
                vec3 hi = (exp((x - c) / a) + b) / 12.0;
                return mix(lo, hi, step(vec3(0.5), x));
            }

            // BT.2408 口径：HDR 参考白 203 nit 对到 SDR 白，高光做软压缩（Reinhard-like）。
            // 最后再做一次 SDR 的 gamma 编码，因为这条管线后面按"显示值"处理。
            vec3 tonemapToSdr(vec3 linearColor, float peakNits) {
                vec3 x = linearColor * (peakNits / 203.0);
                x = x / (vec3(1.0) + x);
                return pow(clamp(x, 0.0, 1.0), vec3(1.0 / 2.2));
            }

            vec4 applyVideoTonemap(vec4 c) {
                if (uTonemapMode < 0.5 || c.a <= 0.0) return c;
                vec3 lin = (uTonemapMode > 1.5) ? hlgToLinear(c.rgb) : pqToLinear(c.rgb);
                // PQ 峰值 10000 nit，HLG 名义 1000 nit。
                float peak = (uTonemapMode > 1.5) ? 1000.0 : 10000.0;
                return vec4(tonemapToSdr(lin, peak), c.a);
            }

            void main() {
                if (uEnhance > 0.001) {
                    vec4 e;
                    if (uEnhanceMode > 1.5) {
                        e = anime4kSample(vTexCoord, uSrcTexel);
                    } else if (uEnhanceMode > 0.5) {
                        e = easuSample(vTexCoord, uSrcTexel, uEasuScale);
                    } else {
                        e = bicubic4(vTexCoord, uSrcTexel);
                    }
                    // 去块效应：只在 8x8 块边界上做定向平滑（两侧差别小才动手）。
                    e = deblockColor(e, vTexCoord, uSrcTexel, vec2(8.0), uDeblock);
                    vec2 slo = uSrcTexel * 0.5;
                    vec2 shi = vec2(1.0) - slo;
                    vec4 s0 = texture2D(uTexture, clamp(vTexCoord + vec2(-uSrcTexel.x, 0.0), slo, shi));
                    vec4 s1 = texture2D(uTexture, clamp(vTexCoord + vec2(uSrcTexel.x, 0.0), slo, shi));
                    vec4 s2 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, -uSrcTexel.y), slo, shi));
                    vec4 s3 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, uSrcTexel.y), slo, shi));
                    vec4 blur = (s0 + s1 + s2 + s3) * 0.25;
                    vec4 t0 = texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0));
                    vec4 t1 = texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0));
                    vec4 t2 = texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y));
                    vec4 t3 = texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y));
                    // 降噪分支: colour-distance weighted neighbour average. The
                    // strength comes from the CPU-side quality probe (images)
                    // or a magnification-scaled fixed value (video); near an
                    // edge the far side's weight collapses, so edges stay put.
                    // uDenoise = 0（干净源/1:1 档）时整段跳过：省 4 次除法 + 点积。
                    if (uDenoise > 0.001) {
                        float w0 = 1.0 / (1.0 + 60.0 * dist2(s0.rgb, e.rgb));
                        float w1 = 1.0 / (1.0 + 60.0 * dist2(s1.rgb, e.rgb));
                        float w2 = 1.0 / (1.0 + 60.0 * dist2(s2.rgb, e.rgb));
                        float w3 = 1.0 / (1.0 + 60.0 * dist2(s3.rgb, e.rgb));
                        vec4 den = (e + s0 * w0 + s1 * w1 + s2 * w2 + s3 * w3) /
                                   (1.0 + w0 + w1 + w2 + w3);
                        e = mix(e, den, uDenoise);
                    }
                    // 方向自适应放大 + 亮度掩蔽局部对比（都随放大档位走）
                    e = edgeDirectedColor(e, vTexCoord, uSrcTexel, uEdgeDirected);
                    e = localContrastColor(e, blur, uLocalContrast);
                    // A light source-space smoothing, then FXAA-lite: find the
                    // edge direction from the screen-pixel luma neighbours and
                    // blend ALONG the edge - this is what removes magnified
                    // stair-steps without blurring the edge itself.
                    e = mix(e, (e + blur) * 0.5, 0.02 * uEnhance);
                    // 细节增强（源像素尺度）: the fine sharpening below works at
                    // ONE SCREEN pixel - at 4-5x magnification that is only
                    // 0.2-0.25 of a source texel, so it cannot fight the blur
                    // that upscaling produces. This unsharp uses the 1-source-
                    // texel neighbourhood (s0..s3) instead, pulling the
                    // transitions BETWEEN source pixels apart again.
                    // 视频的源纹素 unsharp 从 0.60 降到 0.42：这一层会连压缩噪点
                    // 一起拉开，是"毛刺"的主要放大器之一。
                    float detailAmount = 0.42 * uEnhance;
                    if (uEnhanceMode > 1.5) detailAmount *= 0.75;
                    e.rgb = clamp(e.rgb + (e.rgb - blur.rgb) * detailAmount, 0.0, 1.0);
                    // 第二尺度：2 个源纹素半径的局部对比（"通透感"）。高倍率下
                    // 人眼对中频对比最敏感，这一层比 1 纹素的细部 unsharp 更显眼。
                    vec2 wide2 = uSrcTexel * 2.0;
                    vec4 c0 = texture2D(uTexture, clamp(vTexCoord + vec2(-wide2.x, 0.0), slo, shi));
                    vec4 c1 = texture2D(uTexture, clamp(vTexCoord + vec2(wide2.x, 0.0), slo, shi));
                    vec4 c2 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, -wide2.y), slo, shi));
                    vec4 c3 = texture2D(uTexture, clamp(vTexCoord + vec2(0.0, wide2.y), slo, shi));
                    vec4 wideAvg = (c0 + c1 + c2 + c3) * 0.25;
                    float wideAmount = 0.16 * uEnhance;
                    if (uEnhanceMode > 1.5) wideAmount *= 0.75;
                    e.rgb = clamp(e.rgb + (e.rgb - wideAvg.rgb) * wideAmount, 0.0, 1.0);
                    float lM = luma(e.rgb);
                    float lW = luma(t0.rgb);
                    float lE = luma(t1.rgb);
                    float lN = luma(t2.rgb);
                    float lS = luma(t3.rgb);
                    float lMin = min(min(lN, lS), min(min(lW, lE), lM));
                    float lMax = max(max(lN, lS), max(max(lW, lE), lM));
                    float lContrast = lMax - lMin;
                    if (lContrast > 0.05) {
                        vec4 along = (abs(lE - lW) > abs(lS - lN))
                            ? (t2 + t3) * 0.5
                            : (t0 + t1) * 0.5;
                        // Anime4K pushes edges itself; give the edge smoothing
                        // more weight there so its stair-steps get flattened.
                        float aaBoost = uEnhanceMode > 1.5 ? 1.6 : 1.0;
                        // 原来是 0.6：在"最需要清晰度"的高对比边缘上把 60% 的像素
                        // 混成沿边均值，等于先糊一遍再锐化，锐化收不回来。压到 0.15
                        // 只保留去锯齿的那部分。
                        // 视频这一档保留更多去锯齿（0.28）：运动画面里的阶梯边
                        // 比静态图更容易被看成"毛刺"。
                        e = mix(e, along,
                            min(0.28, (0.12 + 0.28 * lContrast) * aaBoost) * uEnhance);
                    }
                    // 边缘自适应：强边缘处给锐化打折（过锐描边在画面运动时会
                    // 逐帧跳变、看起来在闪；闪烁几乎都在高对比边缘上）。
                    float edgeEnergy =
                        abs(dot(e.rgb - blur.rgb, vec3(0.299, 0.587, 0.114)));
                    float uSharpG =
                        uSharp * clamp(1.0 - uHaloGuard * smoothstep(0.02, 0.12, edgeEnergy), 0.0, 1.0);
                    // 噪声门控：平坦区里的"高频"基本是压缩噪点，放大它就是毛刺/闪烁。
                    // lContrast 小（平坦）→ 只给 45%；真有结构 → 满额。
                    float noiseDamp = mix(0.45, 1.0, smoothstep(0.015, 0.09, lContrast));
                    if (uSharpG <= 0.001) {
                        gl_FragColor = applyDeband(clamp(e, 0.0, 1.0));
                        return;
                    }
                    if (uEnhanceMode > 0.5 && uEnhanceMode < 1.5) {
                        // FSR1: RCAS replaces the generic unsharp (single-pass
                        // adaptation of the reference's second pass).
                        vec3 rcas = rcasFilter(
                            e.rgb, t2.rgb, t0.rgb, t1.rgb, t3.rgb,
                            clamp(uSharpG * 2.5, 0.0, 1.0) * noiseDamp);
                        gl_FragColor = applyDeband(clamp(applyVideoTonemap(lumaOnlySharpen(vec4(rcas, 1.0), e, uChromaKeep)), 0.0, 1.0));
                        return;
                    }
                    float eL = dot(e.rgb, vec3(0.299, 0.587, 0.114));
                    float a0 = dot(t0.rgb, vec3(0.299, 0.587, 0.114));
                    float a1 = dot(t1.rgb, vec3(0.299, 0.587, 0.114));
                    float a2 = dot(t2.rgb, vec3(0.299, 0.587, 0.114));
                    float a3 = dot(t3.rgb, vec3(0.299, 0.587, 0.114));
                    float mn = min(min(min(a0, a1), min(a2, a3)), eL);
                    float mx = max(max(max(a0, a1), max(a2, a3)), eL);
                    float amp = sqrt(clamp(mn / max(mx, 0.0001), 0.0, 1.0));
                    // 高倍放大（360p -> 3.2K 这类 4~5x）只用放大算法会显得"平"，
                    // 细节增强要随放大倍数加强；同时把上限从 0.6 提到 0.95。
                    float enhSharp = uSharpG * (1.0 + 0.7 * uEnhance);
                    float sharpCap =
                        mix(0.6, 0.95, clamp((uEnhance - 0.5) / 0.5, 0.0, 1.0));
                    // Anime4K already enhances edges; halve the generic sharpening
                    // on top of it so the mode stops looking over-sharp.
                    float sharpScale = uEnhanceMode > 1.5 ? 0.5 : 1.0;
                    float esharp =
                        min(enhSharp * (0.55 + 0.45 * amp), sharpCap) * sharpScale * noiseDamp;
                    if (esharp <= 0.001) {
                        gl_FragColor = applyDeband(clamp(e, 0.0, 1.0));
                        return;
                    }
                    vec4 es = e * (1.0 + 4.0 * esharp)
                           - (t0 + t1 + t2 + t3) * esharp;
                    gl_FragColor = applyDeband(clamp(applyVideoTonemap(lumaOnlySharpen(es, e, uChromaKeep)), 0.0, 1.0));
                    return;
                }
                vec4 c = texture2D(uTexture, vTexCoord);
                if (uSharp <= 0.001) {
                    gl_FragColor = applyDeband(clamp(applyVideoTonemap(c), 0.0, 1.0));
                    return;
                }
                vec4 nA = texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0));
                vec4 nB = texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0));
                vec4 nC = texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y));
                vec4 nD = texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y));
                // 1:1 档（视频解码到屏宽时走这里）：平坦区锐化 = 放大压缩噪点，
                // 按 4 邻域的亮度跨度打折（0.45 ~ 1.0）。
                float l0 = dot(nA.rgb, vec3(0.299, 0.587, 0.114));
                float l1 = dot(nB.rgb, vec3(0.299, 0.587, 0.114));
                float l2 = dot(nC.rgb, vec3(0.299, 0.587, 0.114));
                float l3 = dot(nD.rgb, vec3(0.299, 0.587, 0.114));
                float lc = max(max(l0, l1), max(l2, l3)) - min(min(l0, l1), min(l2, l3));
                float k = uSharp * mix(0.45, 1.0, smoothstep(0.015, 0.08, lc));
                vec4 s = c * (1.0 + 4.0 * k) - (nA + nB + nC + nD) * k;
                // 与图片同口径：只锐亮度、色度回收，避免 1:1 视频出彩边。
                vec4 sharpened = vec4(clamp(s.rgb, 0.0, 1.0), c.a);
                gl_FragColor = applyDeband(
                    clamp(
                        applyVideoTonemap(lumaOnlySharpen(sharpened, c, uChromaKeep)),
                        0.0, 1.0
                    )
                );
            }
        """


        /**
         * Pre-enhancement shader sources, kept as the automatic fallback.
         *
         * A wallpaper that fails to compile its shader is a black wallpaper, and
         * the enhancement path is opt-in: if a driver rejects the bicubic
         * version (old GPU, mediump quirk), the engine silently falls back to
         * these and keeps working - the uEnhance / uSrcTexel uniform locations
         * are simply -1 then and the extra uniforms are ignored.
         */
        const val IMAGE_FRAGMENT_SHADER_FALLBACK = """
            precision mediump float;
            uniform sampler2D uTexture;
            uniform vec2 uTexelSize;
            uniform float uSharp;
            uniform float uAlpha;
            varying vec2 vTexCoord;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                if (uSharp <= 0.001) {
                    gl_FragColor = vec4(c.rgb, uAlpha);
                    return;
                }
                vec4 s = c * (1.0 + 4.0 * uSharp)
                       - (texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0))
                        + texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0))
                        + texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y))
                        + texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y))) * uSharp;
                gl_FragColor = clamp(vec4(s.rgb, uAlpha), 0.0, 1.0);
            }
        """

        const val VIDEO_FRAGMENT_SHADER_FALLBACK = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            uniform vec2 uTexelSize;
            uniform float uSharp;
            varying vec2 vTexCoord;
            void main() {
                vec4 c = texture2D(uTexture, vTexCoord);
                if (uSharp <= 0.001) {
                    gl_FragColor = c;
                    return;
                }
                vec4 s = c * (1.0 + 4.0 * uSharp)
                       - (texture2D(uTexture, vTexCoord + vec2(-uTexelSize.x, 0.0))
                        + texture2D(uTexture, vTexCoord + vec2(uTexelSize.x, 0.0))
                        + texture2D(uTexture, vTexCoord + vec2(0.0, -uTexelSize.y))
                        + texture2D(uTexture, vTexCoord + vec2(0.0, uTexelSize.y))) * uSharp;
                gl_FragColor = clamp(s, 0.0, 1.0);
            }
        """
}
package com.pocopano.camera

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES31
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Mali-G720 MC7 GPU üzerinde OpenGL ES 3 offscreen EGL context kullanarak
 * tam çözünürlüklü 3072×4096 karelere silindirik projeksiyon (cylindrical warp)
 * uygulayan donanım hızlandırmalı işlem hattı.
 *
 * EGL context'i iş parçacığına bağlıdır: [warpCylindrical] ve [release] hep aynı
 * iş parçacığından çağrılmalıdır.
 */
class GpuWarpPipeline {

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        // Silindirik projeksiyon fragment shader'ı: telefon kendi ekseninde dönerken
        // komşu karelerin yalnızca kaydırılarak üst üste oturmasını sağlar.
        private const val FRAGMENT_SHADER = """#version 300 es
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform sampler2D uTexture;
            uniform float uFocalNorm;

            void main() {
                vec2 centered = vTexCoord - vec2(0.5, 0.5);
                float theta = centered.x / uFocalNorm;
                float h = centered.y;

                float sinT = sin(theta);
                float cosT = cos(theta);
                if (cosT <= 0.001) {
                    fragColor = vec4(0.0, 0.0, 0.0, 0.0);
                    return;
                }

                float srcX = (sinT / cosT) * uFocalNorm + 0.5;
                float srcY = (h / cosT) + 0.5;

                if (srcX < 0.0 || srcX > 1.0 || srcY < 0.0 || srcY > 1.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 0.0);
                } else {
                    fragColor = texture(uTexture, vec2(srcX, srcY));
                }
            }
        """
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program: Int = 0
    private var initialized = false
    private var currentW = 0
    private var currentH = 0

    /** Başarısız olursa exception fırlatır; çağıran taraf CPU yoluna geçmelidir. */
    fun warpCylindrical(source: Bitmap, focalNormalized: Float): Bitmap {
        val w = source.width
        val h = source.height
        var texId = 0
        try {
            ensureEgl(w, h)
            texId = createTextureFromBitmap(source)

            GLES31.glViewport(0, 0, w, h)
            GLES31.glDisable(GLES31.GL_BLEND)
            GLES31.glClearColor(0f, 0f, 0f, 0f)
            GLES31.glClear(GLES31.GL_COLOR_BUFFER_BIT)
            GLES31.glUseProgram(program)

            // glReadPixels alttan üste okur, Bitmap ise üstten alta dizilir. Bu yüzden görüntünün
            // üst satırı (v = 0) framebuffer'ın altına çizilir; aksi halde kare baş aşağı çıkar.
            val quad = floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            )
            val vb: FloatBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(quad)
                    position(0)
                }

            vb.position(0)
            GLES31.glEnableVertexAttribArray(0)
            GLES31.glVertexAttribPointer(0, 2, GLES31.GL_FLOAT, false, 16, vb)

            vb.position(2)
            GLES31.glEnableVertexAttribArray(1)
            GLES31.glVertexAttribPointer(1, 2, GLES31.GL_FLOAT, false, 16, vb)

            GLES31.glActiveTexture(GLES31.GL_TEXTURE0)
            GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, texId)
            GLES31.glUniform1i(GLES31.glGetUniformLocation(program, "uTexture"), 0)
            GLES31.glUniform1f(GLES31.glGetUniformLocation(program, "uFocalNorm"), focalNormalized)

            GLES31.glDrawArrays(GLES31.GL_TRIANGLE_STRIP, 0, 4)

            val outBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES31.glReadPixels(0, 0, w, h, GLES31.GL_RGBA, GLES31.GL_UNSIGNED_BYTE, outBuf)
            outBuf.rewind()
            checkGl("warp")

            val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            outBitmap.copyPixelsFromBuffer(outBuf)
            return outBitmap
        } finally {
            if (texId != 0) GLES31.glDeleteTextures(1, intArrayOf(texId), 0)
        }
    }

    private fun ensureEgl(width: Int, height: Int) {
        if (initialized && width == currentW && height == currentH) return
        release()

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize" }
        // Bundan sonraki bir adım hata verirse release() yarım kalan kaynakları da temizler.
        initialized = true

        val attribList = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0
        ) { "eglChooseConfig" }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }

        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, width,
            EGL14.EGL_HEIGHT, height,
            EGL14.EGL_NONE
        )
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfaceAttribs, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface ${width}x$height" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent" }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        currentW = width
        currentH = height
    }

    private fun createTextureFromBitmap(bitmap: Bitmap): Int {
        val ids = IntArray(1)
        GLES31.glGenTextures(1, ids, 0)
        GLES31.glBindTexture(GLES31.GL_TEXTURE_2D, ids[0])
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MIN_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_MAG_FILTER, GLES31.GL_LINEAR)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_S, GLES31.GL_CLAMP_TO_EDGE)
        GLES31.glTexParameteri(GLES31.GL_TEXTURE_2D, GLES31.GL_TEXTURE_WRAP_T, GLES31.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES31.GL_TEXTURE_2D, 0, bitmap, 0)
        return ids[0]
    }

    private fun buildProgram(vsSource: String, fsSource: String): Int {
        val vs = compileShader(GLES31.GL_VERTEX_SHADER, vsSource)
        val fs = compileShader(GLES31.GL_FRAGMENT_SHADER, fsSource)
        val p = GLES31.glCreateProgram()
        GLES31.glAttachShader(p, vs)
        GLES31.glAttachShader(p, fs)
        GLES31.glLinkProgram(p)
        GLES31.glDeleteShader(vs)
        GLES31.glDeleteShader(fs)
        val status = IntArray(1)
        GLES31.glGetProgramiv(p, GLES31.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES31.GL_TRUE) { "Shader bağlanamadı: ${GLES31.glGetProgramInfoLog(p)}" }
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES31.glCreateShader(type)
        GLES31.glShaderSource(s, src)
        GLES31.glCompileShader(s)
        val status = IntArray(1)
        GLES31.glGetShaderiv(s, GLES31.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES31.GL_TRUE) { "Shader derlenemedi: ${GLES31.glGetShaderInfoLog(s)}" }
        return s
    }

    private fun checkGl(step: String) {
        val error = GLES31.glGetError()
        check(error == GLES31.GL_NO_ERROR) { "GL hatası 0x${error.toString(16)} ($step)" }
    }

    fun release() {
        if (!initialized) return
        if (program != 0) GLES31.glDeleteProgram(program)
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        program = 0
        currentW = 0
        currentH = 0
        initialized = false
    }
}

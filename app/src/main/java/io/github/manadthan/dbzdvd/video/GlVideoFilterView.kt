package io.github.manadthan.dbzdvd.video

import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

private const val TAG = "DbzDvd/GlFilter"

/**
 * Vue OpenGL ES 3.0 qui reçoit la sortie vidéo de libVLC via une SurfaceTexture
 * et applique en une seule passe temps réel le shader assets/shaders/dbz_enhance.frag
 * (Bicubic + AMD CAS + correction couleur Dragon Box + deband + overscan + scanlines CRT).
 */
class GlVideoFilterView(
    context: Context,
    private val onSurfaceReady: (Surface) -> Unit,
    private val onSurfaceDestroyed: () -> Unit,
) : GLSurfaceView(context) {

    private val renderer = DbzVideoRenderer(
        context = context.applicationContext,
        onSurfaceCreated = { surface -> post { onSurfaceReady(surface) } },
        onSurfaceReleased = { post { onSurfaceDestroyed() } },
    )

    init {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
        renderer.onFrameAvailableCallback = { requestRender() }
    }

    fun updateFilterConfig(config: VideoFilterConfig) {
        renderer.updateConfig(config)
        requestRender()
    }

    fun updateSourceSize(width: Int, height: Int, aspectRatio: Float = 4f / 3f) {
        renderer.updateSourceSize(width, height, aspectRatio)
        requestRender()
    }

    /**
     * Retourne le rectangle exact de l'image 4:3 rendue dans cette vue,
     * permettant de mapper précisément les clics tactiles dans les menus DVD.
     */
    fun currentVideoRect(): Rect = renderer.videoRect()

    fun releaseSurface() {
        queueEvent { renderer.release() }
    }
}

private class DbzVideoRenderer(
    private val context: Context,
    private val onSurfaceCreated: (Surface) -> Unit,
    private val onSurfaceReleased: () -> Unit,
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    var onFrameAvailableCallback: (() -> Unit)? = null

    @Volatile
    private var config: VideoFilterConfig = VideoFilterConfig()

    @Volatile
    private var sourceWidth: Int = 720

    @Volatile
    private var sourceHeight: Int = 480

    @Volatile
    private var targetAspect: Float = 4f / 3f

    @Volatile
    private var viewWidth: Int = 1

    @Volatile
    private var viewHeight: Int = 1

    private val frameAvailable = AtomicBoolean(false)

    private var programId: Int = 0
    private var textureId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null

    private var uTextureLoc = -1
    private var uTexMatrixLoc = -1
    private var uSourceSizeLoc = -1
    private var uOverscanLoc = -1
    private var uCasStrengthLoc = -1
    private var uColorGainLoc = -1
    private var uGammaLoc = -1
    private var uBlackLiftLoc = -1
    private var uSaturationLoc = -1
    private var uDebandStrengthLoc = -1
    private var uScanlineStrengthLoc = -1
    private var uUseBicubicLoc = -1

    private val texMatrix = FloatArray(16).apply { android.opengl.Matrix.setIdentityM(this, 0) }

    // Fullscreen quad : (x, y, u, v)
    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f,
                ),
            )
            position(0)
        }

    fun updateConfig(newConfig: VideoFilterConfig) {
        config = newConfig
    }

    fun updateSourceSize(width: Int, height: Int, aspect: Float) {
        if (width > 0 && height > 0) {
            sourceWidth = width
            sourceHeight = height
        }
        if (aspect > 0.1f) {
            targetAspect = aspect
        }
    }

    fun videoRect(): Rect {
        val vw = viewWidth.coerceAtLeast(1)
        val vh = viewHeight.coerceAtLeast(1)
        val viewAspect = vw.toFloat() / vh.toFloat()
        return if (viewAspect > targetAspect) {
            val drawW = (vh * targetAspect).toInt()
            val left = (vw - drawW) / 2
            Rect(left, 0, left + drawW, vh)
        } else {
            val drawH = (vw / targetAspect).toInt()
            val top = (vh - drawH) / 2
            Rect(0, top, vw, top + drawH)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, eglConfig: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        programId = buildProgram(VERTEX_SHADER, loadFragmentShader())
        if (programId == 0) {
            Log.e(TAG, "Échec compilation shader dbz_enhance.frag")
        } else {
            uTextureLoc = GLES30.glGetUniformLocation(programId, "uTexture")
            uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
            uSourceSizeLoc = GLES30.glGetUniformLocation(programId, "uSourceSize")
            uOverscanLoc = GLES30.glGetUniformLocation(programId, "uOverscan")
            uCasStrengthLoc = GLES30.glGetUniformLocation(programId, "uCasStrength")
            uColorGainLoc = GLES30.glGetUniformLocation(programId, "uColorGain")
            uGammaLoc = GLES30.glGetUniformLocation(programId, "uGamma")
            uBlackLiftLoc = GLES30.glGetUniformLocation(programId, "uBlackLift")
            uSaturationLoc = GLES30.glGetUniformLocation(programId, "uSaturation")
            uDebandStrengthLoc = GLES30.glGetUniformLocation(programId, "uDebandStrength")
            uScanlineStrengthLoc = GLES30.glGetUniformLocation(programId, "uScanlineStrength")
            uUseBicubicLoc = GLES30.glGetUniformLocation(programId, "uUseBicubic")
        }

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(sourceWidth, sourceHeight)
            setOnFrameAvailableListener(this@DbzVideoRenderer)
        }
        surfaceTexture = st
        val surf = Surface(st)
        surface = surf
        onSurfaceCreated(surf)
    }

    private fun loadFragmentShader(): String = try {
        context.assets.open(SHADER_ASSET_PATH).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        Log.w(TAG, "Asset $SHADER_ASSET_PATH illisible, repli sur le shader embarqué", e)
        FALLBACK_FRAGMENT_SHADER
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        }
        if (programId == 0) return

        val rect = videoRect()
        // OpenGL Y=0 est en bas de l'écran
        val glBottom = viewHeight - rect.bottom
        GLES30.glViewport(rect.left, glBottom, rect.width(), rect.height())

        val cfg = config
        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUniform1i(uTextureLoc, 0)
        if (uTexMatrixLoc >= 0) GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform2f(uSourceSizeLoc, sourceWidth.toFloat(), sourceHeight.toFloat())
        GLES30.glUniform1f(uOverscanLoc, cfg.overscan)
        GLES30.glUniform1f(uCasStrengthLoc, cfg.casStrength)
        GLES30.glUniform3f(uColorGainLoc, cfg.redGain, cfg.greenGain, cfg.blueGain)
        GLES30.glUniform1f(uGammaLoc, cfg.gamma)
        GLES30.glUniform1f(uBlackLiftLoc, cfg.blackLift)
        GLES30.glUniform1f(uSaturationLoc, cfg.saturation)
        GLES30.glUniform1f(uDebandStrengthLoc, cfg.debandStrength)
        GLES30.glUniform1f(uScanlineStrengthLoc, cfg.scanlineStrength)
        GLES30.glUniform1i(uUseBicubicLoc, if (cfg.useBicubic) 1 else 0)

        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)

        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        frameAvailable.set(true)
        onFrameAvailableCallback?.invoke()
    }

    fun release() {
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        if (programId != 0) {
            GLES30.glDeleteProgram(programId)
            programId = 0
        }
        if (textureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        onSurfaceReleased()
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        if (vShader == 0 || fShader == 0) return 0

        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vShader)
        GLES30.glAttachShader(program, fShader)
        GLES30.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vShader)
        GLES30.glDeleteShader(fShader)

        if (linkStatus[0] == 0) {
            Log.e(TAG, "Link shader échoué : ${GLES30.glGetProgramInfoLog(program)}")
            GLES30.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            Log.e(TAG, "Compilation shader échouée : ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val SHADER_ASSET_PATH = "shaders/dbz_enhance.frag"

        private const val FALLBACK_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTexture;
in vec2 vTexCoord;
out vec4 fragColor;
void main() {
    fragColor = texture(uTexture, vTexCoord);
}
"""

        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""
    }
}

package dev.nostos.ui

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import dev.nostos.voice.Phase
import dev.nostos.voice.VoiceUi
import kotlin.math.sin

// Two slowly moving layers of mist meet over the horizon. This shader reads only uniforms.
private const val SKY = """
uniform float radius;
uniform float time;
uniform float energy;
float hash(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}
float noise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f*f*(3.0-2.0*f);
    return mix(mix(hash(i),hash(i+float2(1,0)),u.x),
               mix(hash(i+float2(0,1)),hash(i+float2(1,1)),u.x), u.y);
}
float mist(float2 p) {
    float v = 0.0;
    float k = 0.52;
    for (int i=0;i<5;i++) {
        v += noise(p) * k;
        p = float2(1.62*p.x + 1.24*p.y, -1.24*p.x + 1.62*p.y) + 11.1;
        k *= 0.5;
    }
    return v;
}
half4 main(float2 xy) {
    float2 uv = (xy-float2(radius))/radius;
    float rim = dot(uv,uv);
    float2 p=uv*(1.0+rim*0.11);
    float t=time;
    float a=mist(float2(p.x*2.0+t*.22,p.y*3.0-t*.24));
    float b=mist(float2(p.x*3.6-t*.29,p.y*4.9+t*.21)+a*1.7);
    float horizon= .04 + .12*sin(p.x*2.2+t*.55)+(.38+energy*.22)*(a-.5)+ .10*(b-.5);
    float h=p.y-horizon;
    float3 sky=mix(float3(.045,.40,.75),float3(.14,.81,1.),smoothstep(-1.15,-.16,h));
    float3 sea=mix(float3(.43,.88,.99),float3(.12,.56,.88),smoothstep(.22,1.28,h));
    float3 color=mix(sky,sea,smoothstep(-.12,.17,h));
    float w=.27+.28*b+energy*.20;
    float fog=1.0-smoothstep(.0,w,abs(h)+.24*(.5-b));
    color=mix(color,float3(.95,.995,1.),clamp(fog*(.58+b),0.,1.));
    float2 sun=p-float2(-.24,-.06+.04*sin(t*.55));
    color+=float3(.29,.08,.0)*exp(-dot(sun,sun)*5.5);
    color+=.075*pow(rim,3.);
    return half4(color,1.);
}
"""

@Composable
fun AssistantOrb(voice: VoiceUi, modifier: Modifier) {
    val motion = rememberInfiniteTransition(label = "Drifting sky")
    val t by motion.animateFloat(0f, 400f, infiniteRepeatable(tween(400_000, easing = LinearEasing)), label = "Clouds")
    val intensity by animateFloatAsState(if (voice.muted) 0f else when (voice.phase) {
        Phase.Speaking -> .8f
        Phase.Capturing, Phase.Listening -> voice.level
        Phase.Thinking, Phase.Transcribing, Phase.Rendering -> .45f
        else -> 0f
    }, tween(160), label = "Voice energy")
    val shader = if (Build.VERSION.SDK_INT >= 33) remember { runCatching { SkyShader() }.getOrNull() } else null
    Canvas(modifier) {
        val r = size.minDimension * .5f
        scale((.96f + .02f * sin(t * 1.6f) + intensity * .04f)) {
            if (Build.VERSION.SDK_INT >= 33 && shader != null && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                shader.draw(this, t, intensity, r)
            } else {
                drawCircle(Brush.verticalGradient(listOf(Color(0xff1474c7), Color(0xff39c2f1),
                    Color(0xffebfcff), Color(0xff86def4), Color(0xff3d9ade)), startY = 0f, endY = r*2))
                // Canvas fallback on Android 12. Drift cloud wisps within the circle.
                clipPath(Path().apply { addOval(androidx.compose.ui.geometry.Rect(center, r)) }) {
                    repeat(15) { i ->
                        val x = r * (i / 7f + .08f * sin(t * .4f + i))
                        val y = r * (.94f + .10f * sin(.6f * i + t*.7f) + .06f * sin(4f * i - t))
                        val width = r * (.27f + .09f * sin(3f*i) + .08f * intensity)
                        drawCircle(Brush.radialGradient(listOf(Color.White.copy(.38f), Color.Transparent),
                            Offset(x,y),width), width, Offset(x,y))
                    }
                }
                drawCircle(Brush.radialGradient(listOf(Foam.copy(.7f), Color.Transparent),
                    Offset(r * (.76f + sin(t)*.12f), r), r*.5f))
            }
            if (voice.muted) drawCircle(Color.Black.copy(.5f))
        }
    }
}

@RequiresApi(33)
private class SkyShader {
    private val shader = RuntimeShader(SKY)
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { shader = this@SkyShader.shader }
    fun draw(scope: DrawScope, t: Float, level: Float, r: Float) {
        shader.setFloatUniform("radius", r)
        shader.setFloatUniform("time", t)
        shader.setFloatUniform("energy", level)
        scope.drawContext.canvas.nativeCanvas.drawCircle(r, r, r, paint)
    }
}

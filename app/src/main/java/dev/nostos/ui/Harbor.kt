package dev.nostos.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import dev.nostos.R
import dev.nostos.Workspace
import kotlin.math.*
import kotlin.random.Random

@Composable
fun Mark(size: Dp = 36.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(32)).background(Ink), contentAlignment = Alignment.Center) {
        Image(painterResource(R.drawable.mark), null, modifier = Modifier.requiredSize(size * 1.18f))
    }
}
@Composable
fun Wordmark() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Mark(35.dp)
        Text("Nostos", style = fonts.headlineMedium, fontSize = 27.sp, fontWeight = FontWeight.Medium)
    }
}

/** A hand-drawn view through a harbour arch. Kept entirely local and resolution independent. */
@Composable
fun Harbor(modifier: Modifier = Modifier) {
    val dark = LocalDark.current
    val frame = if (dark) Color(0xff38546a) else Color(0xffe5d9c8)
    val edge = if (dark) Color(0xff7693aa) else Color(0xffa29480)
    val wall = if (dark) Color(0xff243a50) else Color(0xfff2ebdf)
    Canvas(modifier.aspectRatio(1.06f)) {
        val k = min(size.width / 320f, size.height / 300f)
        withTransform({
            translate((size.width - 320f * k) / 2, (size.height - 300f * k) / 2)
            scale(k, k, Offset.Zero)
        }) {
            fun arch(r: Float, floor: Float = 266f) = Path().apply {
                moveTo(160 - r, floor)
                lineTo(160 - r, 127f)
                arcTo(Rect(160 - r, 127 - r, 160 + r, 127 + r), 180f, 180f, false)
                lineTo(160 + r, floor)
                close()
            }
            fun line(c: Color, x1: Float, y1: Float, x2: Float, y2: Float, width: Float = 1f) =
                drawLine(c, Offset(x1,y1), Offset(x2,y2), width, StrokeCap.Round)
            fun polygon(c: Color, vararg points: Int) {
                drawPath(Path().apply {
                    moveTo(points[0].toFloat(), points[1].toFloat())
                    for (i in 2 until points.size step 2) lineTo(points[i].toFloat(),points[i+1].toFloat())
                    close()
                }, c)
            }

            drawPath(arch(119f), wall)
            drawPath(arch(119f), edge.copy(alpha = .55f), style = Stroke(.9f))
            drawPath(arch(113f), edge.copy(alpha = .32f), style = Stroke(.8f))
            for (i in 0..12) {
                val a = Math.PI * (i / 12.0 - 1.0)
                val x = cos(a).toFloat()
                val y = sin(a).toFloat()
                line(edge.copy(alpha = .4f),160 + 100*x,127 + 100*y,160 + 113*x,127 + 113*y,.75f)
            }
            for (i in 0..3) {
                val y = 153f + i * 30f
                line(edge.copy(alpha = .38f), 47f,y,61f,y,.7f)
                line(edge.copy(alpha = .38f),259f,y,273f,y,.7f)
            }
            drawPath(arch(102f), frame)
            drawPath(arch(100f), edge.copy(alpha = .7f), style = Stroke(1f))
            clipPath(arch(92f)) {
                val sky = if (dark) listOf(Color(0xff112c4b), Color(0xff526985), Color(0xffefad8b))
                    else listOf(Color(0xffbacee0), Color(0xffffe6cb), Color(0xfff9cb9f))
                drawRect(Brush.verticalGradient(sky, startY = 30f, endY = 184f), size = Size(320f, 300f))
                drawCircle(Color(0xffffc791).copy(.17f), 56f, Offset(175f,125f))
                drawCircle(Color(0xffffddaa).copy(.29f), 41f, Offset(175f,125f))
                drawCircle(if (dark) Color(0xffffdc9d) else Color(0xffff9960), 31f, Offset(175f,125f))
                val cloud = Foam.copy(.72f)
                line(cloud,73f,108f,138f,108f,1.5f)
                line(cloud,107f,113f,130f,113f,1.1f)
                line(cloud,190f,137f,250f,137f,1.3f)
                line(cloud,223f,130f,245f,130f,1.2f)
                val far = if (dark) Color(0xff526176) else Color(0xffa1afbe)
                polygon(far,58,140,83,145,98,138,104,140,116,147,127,148,143,157,179,167,185,182,64,197)
                polygon(Color(0xff648299),115,187,171,169,186,165,199,157,211,156,221,149,235,145,255,134,272,182)
                polygon(Color(0xff395f7e),35,139,62,149,76,162,99,168,120,171,141,183,145,188,45,189)
                drawRect(Brush.verticalGradient(listOf(Color(0xff7fa6b6), Color(0xff396786), Ink), startY = 182f, endY = 266f),
                    topLeft = Offset(30f,182f), size = Size(260f,90f))
                polygon(Color(0xff264b67),185,190,199,187,206,182,218,179,225,173,231,174,236,170,260,167,262,192)
                polygon(Foam,211,182,213,156,217,156,220,181)
                polygon(Ink,211,158,211,153,215,150,219,153,219,158)
                line(Sun,214f,155f,216f,155f,1.8f)
                val random = Random(101)
                repeat(105) {
                    val y = 184f + random.nextFloat()*85
                    val x = 54f + random.nextFloat()*206
                    val w = 2f + random.nextFloat()*21
                    line(if (abs(x-163f) < 16f) Color(0xffffc690).copy(.72f) else Foam.copy(.32f), x,y,x+w,y,random.nextFloat()*1.3f+.4f)
                }
                polygon(Ink,96,222,141,222,135,230,108,230)
                polygon(Foam,120,185,120,220,99,220)
                polygon(Color(0xffffc084),123,191,138,220,123,220)
                line(Ink,121f,183f,121f,223f,1.2f)
                line(Foam,101f,231f,138f,231f,1.2f)
                fun bird(x: Float, y: Float, w: Float) {
                    drawPath(Path().apply {
                        moveTo(x-w,y-3)
                        quadraticTo(x-2,y-3,x,y+2)
                        quadraticTo(x+3,y-4,x+w,y-4)
                    }, if (dark) Foam else Ink, style = Stroke(1.6f, cap = StrokeCap.Round))
                }
                bird(126f,88f,11f)
                bird(143f,79f,7f)
                bird(211f,105f,6f)
                polygon(Ink,38,235,76,240,91,252,107,254,115,266,45,266)
                polygon(Ink,191,266,208,249,220,246,236,233,255,228,269,265)
            }
            for (i in 0..2) {
                val left = 35f - i * 10f
                val y = 266f + i * 8
                drawRoundRect(if (i%2==0) frame else wall, Offset(left,y), Size(320-2*left,8f), CornerRadius(2f))
                line(edge.copy(alpha = .5f),left,y,320-left,y,.8f)
            }
            line(edge,5f,290f,315f,290f,1f)
        }
    }
}

@Composable
fun Welcome(w: Workspace) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val wide = maxWidth > 680.dp && maxHeight < 720.dp
        val art = @Composable {
            Harbor(Modifier.widthIn(max = 360.dp).fillMaxWidth(.85f))
        }
        val text = @Composable {
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Welcome home", style = fonts.headlineLarge, textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(14.dp))
                Text("Chat or talk with your own AI. You choose the server. Your history stays on this device.",
                    style = fonts.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 4.dp))
                Spacer(Modifier.height(32.dp))
                Primary("Connect an endpoint", Icons.AutoMirrored.Rounded.ArrowForward) { w.editProfile() }
                TextButton({ w.startOffline() }, Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text("Explore offline", style = fonts.titleSmall)
                }
            }
        }
        if (wide) Row(Modifier.widthIn(max = 950.dp).padding(28.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { art() }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Wordmark(); Spacer(Modifier.height(24.dp)); text()
            }
        } else {
            val height = maxHeight
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = height)
                .padding(horizontal = 26.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally) {
                Wordmark()
                Spacer(Modifier.height(24.dp))
                art()
                Spacer(Modifier.height(28.dp))
                text()
            }
        }
    }
}

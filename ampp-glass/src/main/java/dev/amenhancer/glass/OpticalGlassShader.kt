package dev.amenhancer.glass

// Positions and widths use device pixels. The child shader contains only the scene behind the glass.
internal const val OpticalGlassAgsl = """
uniform shader backdrop;
uniform float4 capsule;
uniform float4 companion;
uniform float4 optics;
uniform float4 touch;
uniform float fusion;
uniform float padding;
uniform float2 sampleSize;
layout(color) uniform half4 tone;

float capsuleDistance(float2 p, float4 body) {
    float radius = min(body.z, body.w);
    float2 q = abs(p - body.xy) - (body.zw - radius);
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
}

float glassDistance(float2 p) {
    float first = capsuleDistance(p, capsule);
    if (touch.z > 0.0) {
        first -= touch.z * (1.0 - smoothstep(0.0, touch.w, length(p - touch.xy)));
    }
    if (companion.w <= 0.0) return first;

    float second = capsuleDistance(p, companion);
    if (fusion <= 0.0) return min(first, second);
    float bridge = max(fusion - abs(first - second), 0.0);
    return min(first, second) - bridge * bridge / (4.0 * fusion);
}

half4 sampleScene(float2 p) {
    return backdrop.eval(clamp(p, float2(0.5), sampleSize - 0.5));
}

float3 sceneColor(half4 sample) {
    // Compose can record a transparent edge outside the source view.
    return float3(sample.rgb) + float3(tone.rgb) * (1.0 - float(sample.a));
}

half4 main(float2 pos) {
    float2 p = pos - padding;
    float distanceToEdge = glassDistance(p);
    float coverage = 1.0 - smoothstep(-0.65, 0.65, distanceToEdge);
    if (coverage <= 0.0) return half4(0.0);

    float bevel = clamp(1.0 + distanceToEdge / optics.x, 0.0, 1.0);
    float2 normalDirection = float2(0.0);
    float3 normal = float3(0.0, 0.0, 1.0);
    float2 refracted = pos;
    if (bevel > 0.0) {
        float2 dx = float2(0.65, 0.0);
        float2 dy = dx.yx;
        float2 gradient = float2(
            glassDistance(p + dx) - glassDistance(p - dx),
            glassDistance(p + dy) - glassDistance(p - dy)
        );
        normalDirection = gradient / max(length(gradient), 0.001);
        normal = normalize(float3(normalDirection * (bevel * bevel * (2.0 + 2.5 * optics.w)), 1.0));
        // Snell refraction of a front-facing ray through an approximate glass bevel.
        float3 ray = refract(float3(0.0, 0.0, -1.0), normal, 0.685);
        refracted += optics.y * ray.xy / max(-ray.z, 0.55);
    }

    float3 rgb = sceneColor(sampleScene(refracted));
    if (bevel > 0.0 && optics.z > 0.0) {
        float2 split = normalDirection * (optics.z * bevel * bevel);
        rgb.r = sceneColor(sampleScene(refracted - split)).r;
        rgb.b = sceneColor(sampleScene(refracted + split)).b;
    }

    const float3 luminanceWeights = float3(0.2126, 0.7152, 0.0722);
    float sceneLight = sqrt(clamp(dot(float3(toLinearSrgb(half3(rgb))), luminanceWeights), 0.0, 1.0));
    float tintLight = sqrt(clamp(dot(float3(toLinearSrgb(tone.rgb)), luminanceWeights), 0.0, 1.0));
    float separation = abs(sceneLight - tintLight);
    rgb = mix(rgb, float3(tone.rgb), 0.05 + 0.16 * separation);

    if (bevel > 0.0) {
        float incidence = 1.0 - normal.z;
        float fresnel = 0.04 + 0.96 * pow(incidence, 5.0);
        float directional = dot(normalDirection, float2(-0.5547, -0.83205));
        float reflection = optics.w * bevel * (0.20 * max(directional, 0.0) + 0.38 * fresnel);
        float darkRim = optics.w * bevel * max(-directional, 0.0) * 0.13;
        rgb = mix(rgb * (1.0 - darkRim), float3(1.0, 0.98, 0.95), reflection);
    }

    float alpha = coverage * (0.81 + 0.15 * separation);
    return half4(clamp(rgb, 0.0, 1.0) * alpha, alpha);
}
"""

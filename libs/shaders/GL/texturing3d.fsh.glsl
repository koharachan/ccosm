layout (location = 0) in vec2 v_colorTexCoords;
layout (location = 1) in float v_intensity;

layout (location = 0) out vec4 v_FragColor;

layout (binding = 0) uniform UBO
{
  mat4 u_modelView;
  mat4 u_projection;
  mat4 u_pivotTransform;
  vec2 u_contrastGamma;
  float u_opacity;
  float u_zScale;
  float u_interpolation;
  float u_isOutlinePass;
};

layout (binding = 1) uniform sampler2D u_colorTex;

void main()
{
  vec4 finalColor = vec4(texture(u_colorTex, v_colorTexCoords).rgb, u_opacity);
  // Keeps buildings distinguishable from the ground in dark styles.
  vec3 color = finalColor.rgb + 0.12 * (1.0 - finalColor.rgb);
  v_FragColor = vec4((v_intensity * 0.4 + 0.62) * color, finalColor.a);
}

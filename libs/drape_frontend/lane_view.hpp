#pragma once

#include "drape_frontend/arrow3d.hpp"
#include "drape_frontend/frame_values.hpp"
#include "drape_frontend/lane_geometry.hpp"

#include "drape/color.hpp"
#include "drape/mesh_object.hpp"
#include "drape/pointers.hpp"
#include "drape/render_state.hpp"

#include "geometry/screenbase.hpp"

#include <memory>
#include <optional>
#include <vector>

namespace gpu
{
class ProgramManager;
}  // namespace gpu

namespace df
{
/// Draws lanes of the route, the predicted lane and a compass around the car.
class LaneView
{
public:
  LaneView();

  /// @param road nullptr removes the road.
  void SetRoad(std::shared_ptr<LaneRoad const> const & road);
  bool HasRoad() const { return m_geometry != nullptr; }

  /// Moves the car to the predicted lane.
  /// @return nothing if the car isn't on the road.
  std::optional<LaneGeometry::Pose> UpdatePosition(m2::PointD const & position);
  /// Width of a lane in mercator near the car.
  double GetLaneWidth() const;

  void Render(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng, ScreenBase const & screen,
              FrameValues const & frameValues);
  /// Draws the car with the compass.
  void RenderCar(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng, ScreenBase const & screen,
                 FrameValues const & frameValues, bool isObsolete);

  void SetVisible(bool isVisible);

  void ClearContextDependentResources();

private:
  struct Vertices
  {
    std::vector<float> m_positions;
    std::vector<float> m_normals;
    std::vector<float> m_colors;
  };

  void Build(ref_ptr<dp::GraphicsContext> context, bool isDark);
  void AddTriangle(Vertices & vertices, m2::PointD const & a, m2::PointD const & b, m2::PointD const & c,
                   glsl::vec4 const & colorA, glsl::vec4 const & colorB, glsl::vec4 const & colorC) const;
  void AddQuad(Vertices & vertices, m2::PointD const & a, m2::PointD const & b, m2::PointD const & c,
               m2::PointD const & d, glsl::vec4 const & colorAB, glsl::vec4 const & colorCD) const;
  template <typename LeftFn, typename RightFn, typename ColorFn>
  void AddRibbon(Vertices & vertices, double beginM, double endM, double stepM, LeftFn const & left,
                 RightFn const & right, ColorFn const & color) const;
  void AddArrow(Vertices & vertices, double distanceM, double offsetM, uint8_t arrow, glsl::vec4 const & color) const;
  void AddMarkings(Vertices & vertices, bool isDark) const;
  Vertices MakeBand(bool isDark) const;
  Vertices MakeCompass(ScreenBase const & screen, bool isDark) const;
  void RenderMesh(ref_ptr<dp::GraphicsContext> context, ref_ptr<gpu::ProgramManager> mng, ScreenBase const & screen,
                  FrameValues const & frameValues, dp::MeshObject & mesh) const;
  void UpdateMesh(ref_ptr<dp::GraphicsContext> context, drape_ptr<dp::MeshObject> & mesh, Vertices && vertices,
                  char const * name) const;
  double GetFade(double distanceM) const;

  std::shared_ptr<LaneRoad const> m_source;
  std::unique_ptr<LaneGeometry> m_geometry;
  bool m_isLeftHandTraffic = false;
  bool m_isChinese = false;

  dp::RenderState m_state;
  drape_ptr<dp::MeshObject> m_road;
  drape_ptr<dp::MeshObject> m_band;
  drape_ptr<dp::MeshObject> m_markings;
  drape_ptr<dp::MeshObject> m_compass;
  drape_ptr<Arrow3d> m_carBody;
  drape_ptr<Arrow3d> m_carGlass;
  drape_ptr<Arrow3d> m_carLights;

  m2::PointD m_pivot;
  double m_beginM = 0.0;
  double m_endM = 0.0;
  bool m_isDark = false;

  double m_distanceM = -1.0;
  LaneGeometry::Pose m_pose;
};
}  // namespace df

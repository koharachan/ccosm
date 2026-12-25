#include "app/organicmaps/sdk/Framework.hpp"
#include "app/organicmaps/sdk/core/jni_helper.hpp"

#include "routing/route_summary.hpp"
#include "routing/routing_options.hpp"

namespace
{
routing::VehicleType GetVehicleType(jint router)
{
  switch (static_cast<routing::RouterType>(router))
  {
  case routing::RouterType::Vehicle: return routing::VehicleType::Car;
  case routing::RouterType::Bicycle: return routing::VehicleType::Bicycle;
  default: return routing::VehicleType::Pedestrian;
  }
}
}  // namespace

extern "C"
{
JNIEXPORT jobjectArray JNICALL Java_app_organicmaps_sdk_routing_RouteAlternatives_nativeGetRoutes(JNIEnv * env, jclass)
{
  static jclass const clazz = jni::GetGlobalClassRef(env, "app/organicmaps/sdk/routing/RouteSummary");
  // RouteSummary(int timeSec, double distanceM, int ascentM, int trafficLights, int label)
  static jmethodID const ctor = jni::GetConstructorID(env, clazz, "(IDIII)V");

  return jni::ToJavaArray(env, clazz, frm()->GetRoutingManager().GetRouteSummaries(),
                          [](JNIEnv * env, routing::RouteSummary const & r)
  {
    return env->NewObject(clazz, ctor, static_cast<jint>(r.m_timeSec), static_cast<jdouble>(r.m_distanceM),
                          r.m_hasAscent ? static_cast<jint>(r.m_ascentM) : -1, static_cast<jint>(r.m_trafficLights),
                          static_cast<jint>(r.m_label));
  });
}

JNIEXPORT jint JNICALL Java_app_organicmaps_sdk_routing_RouteAlternatives_nativeGetSelectedIndex(JNIEnv *, jclass)
{
  return static_cast<jint>(frm()->GetRoutingManager().GetSelectedRouteIndex());
}

JNIEXPORT jboolean JNICALL Java_app_organicmaps_sdk_routing_RouteAlternatives_nativeSelect(JNIEnv *, jclass, jint index)
{
  return static_cast<jboolean>(frm()->GetRoutingManager().SelectRoute(static_cast<size_t>(index)));
}

JNIEXPORT void JNICALL Java_app_organicmaps_sdk_routing_RouteAlternatives_nativeSetArrivalText(JNIEnv * env, jclass,
                                                                                               jstring text)
{
  frm()->GetRoutingManager().SetArrivalText(jni::ToNativeString(env, text));
}

JNIEXPORT jintArray JNICALL Java_app_organicmaps_sdk_routing_RoutePreference_nativeGetSupported(JNIEnv * env, jclass,
                                                                                                jint router)
{
  std::vector<jint> values;
  for (auto const p : routing::GetSupportedRoutePreferences(GetVehicleType(router)))
    values.push_back(static_cast<jint>(p));

  auto const size = static_cast<jsize>(values.size());
  jintArray result = env->NewIntArray(size);
  env->SetIntArrayRegion(result, 0, size, values.data());
  return result;
}

JNIEXPORT jint JNICALL Java_app_organicmaps_sdk_routing_RoutePreference_nativeGet(JNIEnv *, jclass, jint router)
{
  return static_cast<jint>(routing::LoadRoutePreference(GetVehicleType(router)));
}

JNIEXPORT void JNICALL Java_app_organicmaps_sdk_routing_RoutePreference_nativeSet(JNIEnv *, jclass, jint router,
                                                                                  jint preference)
{
  routing::SaveRoutePreference(GetVehicleType(router), static_cast<routing::RoutePreference>(preference));
}
}

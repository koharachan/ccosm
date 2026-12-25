#pragma once

#include <optional>
#include <string>
#include <type_traits>
#include <utility>
#include <vector>

#include "3party/skarupke/flat_hash_map.hpp"
#include "boost/container_hash/hash.hpp"
#include "routing/vehicle_mask.hpp"

namespace routing
{
class RoutingOptions
{
public:
  enum Option : uint8_t
  {
    Usual = 1u << 0,
    Toll = 1u << 1,
    Motorway = 1u << 2,
    Ferry = 1u << 3,
    Dirty = 1u << 4,
    Steps = 1u << 5,
    Paved = 1u << 6,

    Max = (1u << 6) + 1
  };
  
  using OptionType = std::underlying_type_t<Option>;

  static constexpr OptionType kPedestrianOptionsMask = Ferry + Dirty + Steps + Paved;
  static constexpr OptionType kBicycleOptionsMask = Ferry + Dirty + Steps + Paved;
  static constexpr OptionType kVehicleOptionsMask = Toll + Motorway + Ferry + Dirty + Paved;

  RoutingOptions() = default;
  explicit RoutingOptions(OptionType mask, routing::VehicleType type) : m_options(mask), m_vehicle(type) {}

  static RoutingOptions LoadOptionsFromSettings(VehicleType type);
  static void SaveOptionsToSettings(RoutingOptions options);

  void Add(Option type);
  void Remove(Option type);
  bool Has(Option type) const;

  void setVehicleType(VehicleType vt) { m_vehicle = vt; }

  OptionType GetOptions() const { return m_options; }

private:
  OptionType m_options = 0;
  VehicleType m_vehicle = VehicleType::Car;
};

/// What the user wants the route to be optimized for. Values are stored in settings and mirrored in Java.
enum class RoutePreference : uint8_t
{
  Recommended = 0,
  PreferMotorways = 1,
  AvoidMotorways = 2,
  AvoidTolls = 3,
  BigRoads = 4,
  Fastest = 5,
  Shortest = 6,
  AvoidSteps = 7,
  SmallRoads = 8,

  Count
};

/// \returns preferences which make sense for |type|. Empty if they are not supported.
std::vector<RoutePreference> GetSupportedRoutePreferences(VehicleType type);
RoutePreference LoadRoutePreference(VehicleType type);
/// Unsupported for |type| preference is ignored.
void SaveRoutePreference(VehicleType type, RoutePreference preference);
/// Adds an avoid option required by |preference|, if any.
void ApplyRoutePreference(RoutePreference preference, RoutingOptions & options);
std::string DebugPrint(RoutePreference preference);

class RoutingOptionsClassifier
{
public:
  RoutingOptionsClassifier();

  std::optional<RoutingOptions::Option> Get(uint32_t type) const;
  static RoutingOptionsClassifier const & Instance();

private:
  ska::flat_hash_map<uint32_t, RoutingOptions::Option, boost::hash<uint32_t>> m_data;
};

RoutingOptions::Option ChooseMainRoutingOption(RoutingOptions options, bool isCarRouter);

std::string DebugPrint(RoutingOptions const & routingOptions);
std::string DebugPrint(RoutingOptions::Option type);

/// Options guard for debugging/tests.
class RoutingOptionSetter
{
public:
  explicit RoutingOptionSetter(RoutingOptions::OptionType optionssMask, VehicleType type);
  ~RoutingOptionSetter();

private:
  RoutingOptions m_saved;
};
}  // namespace routing

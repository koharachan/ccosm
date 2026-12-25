#include "platform/online_mode.hpp"

#include "platform/platform.hpp"
#include "platform/settings.hpp"

#include <string_view>

namespace platform
{
namespace
{
std::string_view constexpr kOnlineModeKey = "OnlineMode";
}  // namespace

bool IsOnlineModeAllowed()
{
  bool allowed;
  return !settings::Get(kOnlineModeKey, allowed) || allowed;
}

void SetOnlineModeAllowed(bool allowed)
{
  settings::Set(kOnlineModeKey, allowed);
}

bool IsOnline()
{
  return IsOnlineModeAllowed() && Platform::IsConnected();
}
}  // namespace platform

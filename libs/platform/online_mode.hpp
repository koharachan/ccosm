#pragma once

namespace platform
{
/// Online maps, search and routing are used if there is a network connection, and downloaded maps are used otherwise.
/// The user may forbid using online services.
bool IsOnlineModeAllowed();
void SetOnlineModeAllowed(bool allowed);

/// @return true if online services are allowed and the device is connected.
bool IsOnline();

/// Public services require applications to introduce themselves.
char constexpr kOnlineUserAgent[] = "ccosm (+https://github.com/koharachan/ccosm)";
}  // namespace platform

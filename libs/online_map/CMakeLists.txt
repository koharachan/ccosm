project(online_map)

set(SRC
  mvt.cpp
  mvt.hpp
  online_map.cpp
  online_map.hpp
  tile_features.cpp
  tile_features.hpp
)

omim_add_library(${PROJECT_NAME} ${SRC})

target_link_libraries(${PROJECT_NAME}
  PUBLIC
    base
    geometry
    indexer
  PRIVATE
    coding
    cppjansson
    platform
    tess2
)

omim_add_test_subdirectory(online_map_tests)

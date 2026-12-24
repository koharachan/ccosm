project(online_map_tests)

set(SRC online_map_tests.cpp)

omim_add_test(${PROJECT_NAME} ${SRC})

target_link_libraries(${PROJECT_NAME}
  PRIVATE
    online_map
    indexer
    platform
)

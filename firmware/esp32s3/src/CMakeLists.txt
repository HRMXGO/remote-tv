# Main component: device code + the shared TLS server. The pure core
# (lib/rtvcore) and ArduinoJson are built by PlatformIO's library manager.
FILE(GLOB app_sources ${CMAKE_SOURCE_DIR}/src/device/*.cpp ${CMAKE_SOURCE_DIR}/src/net/*.cpp)
idf_component_register(SRCS ${app_sources} INCLUDE_DIRS ".")

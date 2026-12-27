idf_component_register(
    SRCS
        "app_main.cpp"
        "ble_transport.cpp"
        "battery_status.cpp"
        "debug_display.cpp"
        "status_screen.cpp"
    INCLUDE_DIRS "."
    REQUIRES hawknet_core bt nvs_flash esp_adc driver esp_timer esp_lcd esp_driver_spi
)

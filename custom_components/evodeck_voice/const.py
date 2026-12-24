DOMAIN = "evodeck_voice"

CONF_BASE_URL = "base_url"
CONF_SITE_ID = "site_id"
CONF_HA_TOKEN = "ha_token"
CONF_ALLOW_OPEN = "allow_open"
CONF_PARKED_ENTITY = "parked_entity"

# Сервера по умолчанию нет: пользователь указывает адрес logsrv.
DEFAULT_BASE_URL = ""
DEFAULT_TIMEOUT = 8

# key -> names and relay command IDs
COVERS = {
    "windows": {
        "name": "Окна в машине",
        "device_class": "window",
        "open": "car.windows.open_all",
        "close": "car.windows.close_all",
    },
    "sunroof": {
        "name": "Люк в машине",
        "device_class": "window",
        "open": "car.sunroof.open",
        "close": "car.sunroof.close",
    },
    "sunshade": {
        "name": "Шторка в машине",
        "device_class": "shade",
        "open": "car.sunshade.open",
        "close": "car.sunshade.close",
    },
}

import os


def _clean(v: str) -> str:
    return (v or "").strip()


def _int(name: str, default: int) -> int:
    # Пустое/кривое значение в .env (LOG_MAX_UPLOAD_MB=) раньше роняло сервер
    # на старте ValueError; берём значение по умолчанию.
    try:
        return int(_clean(os.getenv(name, "")) or default)
    except ValueError:
        return default


class Config:
    # Ключ, который шлёт клиент в заголовке X-Api-Key (приём логов).
    API_KEY = _clean(os.getenv("LOG_API_KEY", ""))
    # Ключ только на чтение обновлений (latest/download). Не даёт писать логи.
    # Если не задан — используется API_KEY (обратная совместимость).
    UPDATE_KEY = _clean(os.getenv("LOG_UPDATE_KEY", "")) or API_KEY
    # Ключ администратора для просмотра/скачивания (X-Admin-Key).
    ADMIN_KEY = _clean(os.getenv("LOG_ADMIN_KEY", ""))
    # Куда складывать логи внутри контейнера (том монтируется сюда).
    DATA_DIR = _clean(os.getenv("LOG_DATA_DIR", "/data/logs"))
    # Куда складывать APK для самообновления приложения.
    APP_DIR = _clean(os.getenv("LOG_APP_DIR", "/data/app-dist"))
    # Мульти-тенантный голосовой мост: сайты, очередь команд, результаты.
    VOICE_DIR = _clean(os.getenv("LOG_VOICE_DIR", "/data/voice"))
    # Необязательный инвайт для самостоятельного создания сайта на публичном
    # сервере. Пусто = самостоятельная регистрация выключена.
    VOICE_INVITE = _clean(os.getenv("LOG_VOICE_INVITE", ""))
    VOICE_CLAIM_PER_HOUR = _int("LOG_VOICE_CLAIM_PER_HOUR", 5)
    # Привязки «Обучения действиям» по прошивкам.
    LEARNED_DIR = _clean(os.getenv("LOG_LEARNED_DIR", "")) or "/data/learned"
    # Сколько разных машин должны одинаково проверить привязку, чтобы она раздавалась без администратора.
    LEARNED_MIN_DEVICES = _int("LOG_LEARNED_MIN_DEVICES", 2)
    # Максимальный размер одного файла, МБ.
    MAX_UPLOAD_MB = _int("LOG_MAX_UPLOAD_MB", 64)
    # Публичный адрес (для справки/README), напр. https://logs.example.com:8443
    BASE_URL = _clean(os.getenv("LOG_BASE_URL", ""))
    # Fail-closed: при пустых ключах доступ запрещён, если это явно не разрешено
    # для локальной отладки (LOG_ALLOW_NO_AUTH=1).
    ALLOW_NO_AUTH = _clean(os.getenv("LOG_ALLOW_NO_AUTH", "")).lower() in ("1", "true", "yes")


config = Config()

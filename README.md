# MapKiTYa

MapKiTYa — прототип планирования маршрутов муниципальной спецтехники. Сервер на Flask загружает границы и линии из KML, делит территорию на зоны, распределяет работу между машинами и экспортирует маршруты в KML и GeoJSON. Android-клиент на Kotlin показывает слои карты и запускает расчёты через API сервера.

[Установка и проверка](municipal-routing/README.md) · [Лицензия MIT](LICENSE)

MapKiTYa is a municipal fleet routing prototype with a Flask API and a Kotlin Android client. It reads KML boundaries and line segments, assigns work by zone, and exports planned routes to KML and GeoJSON.

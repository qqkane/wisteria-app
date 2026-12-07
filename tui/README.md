# wisteria TUI

Терминальная панель для `wisteria-app` — замена GUI на каждый день. Один
файл на Python, без внешних TUI-библиотек.

```
 WISTERIA                                 ⚠ WisteriaDesktop запущен — закрою при подключении
 ● CONNECTED  Owercone · wisteria · exit 83.141.86.70 · rtt 98 ms · pid 490340
    №   ИМЯ                                  ТИП       АДРЕС                          ПИНГ
 ───────────────────────────────────────────────────────────────────────────────────────
 ›  1 ● Owercone                             wisteria  w1.klenoviy.com:443           39 ms
    2 ○ Owercone                             wisteria  w2.klenoviy.com:443           48 ms
    3 ○ owercone-v6                          wisteria  [2a12:5940:6b41::2]:443         —
    4 ○ ower · hysteria2                     hysteria2 media.owercone.ru:8443          —
    5 ○ ower · vless-httpupgrade             vless     media.owercone.ru:8080        19 ms
 [ Подключить ] [ Отключить ] [ + Конфиг ] [ Обновить ] [ Выход ] [ RU ]
  ↑↓ выбор · ⏎ подключить · a добавить · x удалить · d выкл · r обновить · q выход
```

## Что умеет

* Все протоколы из стора приложения: `wisteria`, `vless`, `hysteria2`,
  `vmess`, `ss`, `trojan`, `tuic`. Wisteria идёт через нативное ядро,
  остальные — через `sing-box` (в TUN-режиме — единым процессом `sing-box`).
* Двухпанельный интерфейс (на широких экранах ≥ 104 колонок) с 3D-логотипом,
  фиолетовой палитрой 256 цветов, цветовой индикацией пинга и вкладками:
  **Обзор** (инспектор профиля, exit IP, health-срез, пул серверов),
  **Диагностика** (версии ядер, preflight `CAP_NET_ADMIN` / `/dev/net/tun` / IPv6),
  **Логи** (живой tail core/TUN логов, `auto-follow`),
  **Настройки** (редактирование `TUN`, `strict_route`, `bypass_ru`, `preset`,
  `remote_dns`, `route_direct`, `route_block`, а также opt-in флагов RC-ядра
  `quiet_health`, `intls_shaping`, `tls_fingerprint`).
* Поиск по профилям (`/`), TCP-пинг (`p` / `P`), переключение пресета (`v`).
* Подключение, переключение серверов, TUN-режим, отключение.
* Добавление конфигов по ссылке: `wisteria://`, `wisteria://bundle`, `vless://`,
  `hy2://`, `vmess://`, `ss://`, `trojan://`, `tuic://`, а также подписки по
  `http(s)://` (с теми же `X-Device-*` заголовками, что у приложения).
* Работает с теми же файлами, что и приложение, поэтому профили видны
  в обе стороны: `~/.config/wisteria-desktop/profiles.json`.

## Установка

```bash
cd tui
chmod +x wisteria
ln -s "$PWD/wisteria" ~/.local/bin/wisteria
wisteria
```

Нужны: `python3` (3.10+), `curl`, `python-cryptography` (для генерации
клиентского ключа при импорте wisteria-профиля), ядра `wisteria-client` и
`sing-box` из приложения (`~/.config/wisteria-desktop/bin/`).

## Управление

| Клавиша | Действие |
|---|---|
| `↑` `↓` / `j` `k` | выбор профиля / пункта настроек |
| `⏎` | подключить / переключить / изменить настройку |
| `Tab` | переключить фокус (список ↔ правая панель) |
| `/` | поиск / фильтр профилей (`Esc` — сброс) |
| `p` / `P` | TCP-пинг выбранного / всех профилей |
| `v` | сменить пресет профиля (`fast`/`balance`/`stealth`) |
| `t` | включить / выключить режим TUN |
| `i` / `w` / `o` / `s` | Обзор · Диагностика · Логи · Настройки |
| `c` / `f` / `C` | в Логах: источник (`core`/`tun`/`both`) · follow · очистить |
| `d` | выключить VPN |
| `a` / `+` | добавить конфиг по ссылке |
| `x` | удалить профиль |
| `r` | перечитать стор |
| `1`…`9` | быстрый выбор профиля |
| `l` | язык интерфейса RU / EN (по умолчанию RU) |
| `?` | справка по клавишам |
| `q` | выход |

Кнопки внизу панели кликабельны мышью; кнопка `[ RU ]` / `[ EN ]`
переключает язык. Выбор сохраняется в `~/.config/wisteria-desktop/tui.json`.

Выключение и переключение при запущенном `WisteriaDesktop` требуют
подтверждения: панель закрывает приложение, иначе оно перезапустит своё
ядро. Без VPN пропадает доступ к ИИ и моделям — панель об этом
предупреждает.

## CLI

```bash
wisteria --list
wisteria --status
wisteria --connect 1            # номер, id или имя
wisteria --connect vless --kill-app
wisteria --add 'vless://...'
wisteria --add 'https://panel.example/sub/...'
cat links.txt | wisteria --add -
wisteria --disconnect
```

`--disconnect` ставит флаг `~/.config/wisteria-desktop/.vpn-disabled`:
watchdog не поднимет VPN обратно, пока панель снова не подключится.

## Ограничения

* Linux only.
* Активный профиль любого типа поднимается `wisteria-watchdog` раз в минуту
  (`wisteria --ensure`), если GUI-приложение закрыто, а VPN не выключен вручную.
* Плагины `ss://` (obfs/v2ray-plugin) не поддерживаются — как и в самом
  приложении.

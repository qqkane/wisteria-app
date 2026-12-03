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
  остальные — через `sing-box`.
* Подключение, переключение серверов, выключение.
* Добавление конфигов по ссылке: `wisteria://`, `vless://`, `hy2://`,
  `vmess://`, `ss://`, `trojan://`, `tuic://`, а также подписки по
  `http(s)://` (с теми же `X-Device-*` заголовками, что у приложения).
* Живой статус: активный профиль, exit IP, RTT, PID ядра.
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
| `↑` `↓` / `j` `k` | выбор профиля |
| `⏎` | подключить / переключить |
| `d` | выключить VPN |
| `a` / `+` | добавить конфиг по ссылке |
| `x` | удалить профиль |
| `r` | перечитать стор |
| `1`…`9` | быстрый выбор |
| `l` | язык интерфейса RU / EN (по умолчанию RU) |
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

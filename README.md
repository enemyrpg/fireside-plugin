# Fireside – RuneLite plugin

Fireside shows how your Old School RuneScape account is doing: where your
play time goes, your XP, loot, kill counts, bank and more, on a dashboard of
your own. This RuneLite plugin collects that data from your own game and
sends it to a Fireside server that you, or someone you trust, runs. There is
no central Fireside service and no telemetry. Nothing is sent until you set
up a server and turn on **Send data**.

**Contents**

1. [What you get](#what-you-get)
2. [You need a server](#you-need-a-server)
3. [Getting started](#getting-started)
4. [What is sent, and when](#what-is-sent-and-when)
5. [Settings](#settings)
6. [Queue and offline play](#queue-and-offline-play)
7. [Disclaimer](#disclaimer)
8. [License](#license)

## What you get
- **Where your time goes:** screen time and AFK time per day and week, and
  your play sessions.
- **XP:** progress per skill over time.
- **Loot and kill counts** per boss, with kill times and personal bests.
- **Raid purples** for you and your team, with a tracker to split them.
- **Bank value over time**, and what is in your bank.
- **Quests and achievement diaries.**
- **Pets**, and where they came from.
- **Collection log**, if your server is set up to fetch it from
  [RuneProfile](https://runeprofile.com) and you turn it on for your account.
  This is optional and done by the server; the plugin sends nothing to
  RuneProfile, and RuneProfile profiles are public.
- **A weekly summary** of all of the above.

Your data stays on your own server.

<img src="docs/images/home-mobile.png" alt="Home on a phone: time played this week, XP, loot and kills, and the latest sessions, level-ups and collection log items. The account is offline" width="250"> <img src="docs/images/loot-kc-mobile.png" alt="Loot and KC on a phone: loot value for all time, the number of drops and loot by source" width="250"> <img src="docs/images/bank-mobile.png" alt="Bank on a phone: net worth and cash, when the bank was last updated, and the bank tabs as in the game" width="250">

## You need a server
The plugin sends to a [Fireside server](https://github.com/enemyrpg/fireside),
run by you or someone you trust, and it needs `https` unless the server runs
on the same computer as RuneLite. Plugin 0.2.0 needs Fireside server 0.4.0 or
newer (contract 1.44.0).

## Getting started
1. Install Fireside from RuneLite's **Plugin Hub**.
2. In your Fireside dashboard, create an API key under **Settings → API
   keys**. On a server run by someone else, the admin may create it for you.
3. In the plugin settings, set **Server URL** to the server's address, such
   as `https://dashboard.example.com` (without `/api/v1`). For a server on
   your own PC, `http://127.0.0.1:3100` also works.
4. Paste the **API key**.
5. Turn on **Send data**.
6. Open the Fireside side panel and press **Test connection**. It shows
   **Connected** when everything works. Otherwise it says what is wrong:
   invalid API key, wrong server URL, **https required** (plain `http` to
   another computer, nothing is sent), server too old, or that it can't reach
   the server and keeps retrying. It also warns if your clock is more than a
   minute off.

## What is sent, and when
Everything goes to the server URL you set, and nowhere else. Like any web
request, the server can see your IP address.

The plugin collects events in a queue on your computer and sends them
together, in a **sync**:

- when you log in,
- when you log out,
- when you press **Sync now** in the side panel,
- shortly after a raid in which a purple dropped, and
- otherwise at most once every **60 minutes**.

Nothing else sends. There is no live data and no heartbeat: the dashboard
shows what you had at the last sync.

| Data                                                                                        | Setting (default)            | Created                                                           | Sent                                                               |
| ------------------------------------------------------------------------------------------- | ---------------------------- | ----------------------------------------------------------------- | ------------------------------------------------------------------ |
| Session start: display name, account type, world and world types, plugin version             | Always while sending is on   | Login and world hop                                               | At login, otherwise with the next sync                             |
| Session end and summary (active and AFK time), AFK periods                                  | Always while sending is on   | Logout, world hop, client closed, plugin stopped; end of AFK time | With the next sync (logout always syncs)                           |
| XP and levels                                                                               | XP (on)                      | Login, logout, and every 5 minutes if your XP changed             | With the next sync                                                 |
| Loot (never another player's name)                                                          | Loot (on)                    | When you get it                                                   | With the next sync                                                 |
| Kill counts, kill times and personal bests, raid PBs from The Fractured Archive              | Kill counts (on)             | When the game shows them                                          | With the next sync                                                 |
| Raid purples ("you" or "a teammate", never a name)                                          | Raid purples (on)            | End of the raid                                                   | A few seconds after the raid ends, with the whole queue            |
| Bank, potion storage, inventory and equipment                                               | Bank (on)                    | Read when you close the bank; only the latest is kept             | At logout, and on a world hop at most once an hour, only if changed |
| Quests and achievement diaries                                                              | Quests and diaries (on)      | After login, and when they change                                 | With the next sync                                                 |
| Pets                                                                                        | Pets (on)                    | When the game says you got one                                    | With the next sync                                                 |
| Item, skill and boss icons from your own client                                             | Upload item icons (**off**)  | New items; once per login, icons the server lacks                 | Right after a sync                                                 |

Every event also carries RuneLite's account hash, which tells your accounts
apart (it is not your name).

**Never sent:** your location in the game, the text of chat messages, other
players' names (loot from players has no name, and a raid purple is only
"you" or "a teammate"), and your Jagex password or login. Fireside never asks
for them.

The full list, field by field, and what the server stores and for how long:
[What data Fireside collects](https://github.com/enemyrpg/fireside/blob/main/docs/data-collected.md).

## Settings

### Server

| Setting        | Default | What it does                                                                                                                                                              |
| -------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Server URL** | empty   | The address of your Fireside server, without `/api/v1`. Must be `https`, unless the server is on this computer. The plugin only talks to this host and never follows redirects |
| **API key**    | empty   | The key from your dashboard (**Settings → API keys**). Stored by RuneLite as a secret setting and never logged                                                             |
| **Send data**  | off     | Turns sending on. Nothing is sent until the server URL and API key are also set                                                                                           |

### Data

Each kind of data can be turned off. Sessions and AFK time are always sent
while **Send data** is on. Bank, quests and diaries, and pets only run on
normal worlds (not Leagues, Deadman or beta worlds).

| Setting                | Default   | What it does                                                                                     |
| ---------------------- | --------- | ------------------------------------------------------------------------------------------------ |
| **XP**                 | on        | XP and level for every skill                                                                     |
| **Loot**               | on        | Loot from RuneLite's Loot Tracker                                                                |
| **Kill counts**        | on        | Boss and raid kill counts, kill times and personal bests, and raid PBs                           |
| **Raid purples**       | on        | Raid unique drops for you and your team, as "you" or "a teammate", never a name                  |
| **Bank**               | on        | Bank, potion storage, inventory and equipment                                                    |
| **Quests and diaries** | on        | Quest states, quest points and completed achievement diary tiers                                 |
| **Pets**               | on        | Pet drops: which pet message the game showed, and a guess at the pet and where it came from      |
| **Upload item icons**  | **off**   | Icons from your own client, so the dashboard can show them. Without it, the dashboard shows initials |
| **AFK threshold**      | 5 minutes | Minutes without input or XP before time counts as AFK (1–60). Statistics only, no in-game alerts |

**Loot** needs RuneLite's Loot Tracker plugin. The side panel warns if it is
turned off.

**Kill counts** also covers raid PBs: when you open The Fractured Archive's
records table yourself, your own PBs per team size are sent. The plugin
never opens the table for you. It also covers the kill count attached to
loot and raid purples.

**Bank** sends your bank as the game has it: tabs, order, placeholders and
bank fillers, with inventory and equipment as they were at the same moment.
The bank is read when you close it, but only the latest read is kept, and it
is sent when you log out, close the client or stop the plugin, and on a world
hop at most once an hour per account (remembered across restarts). A bank
that has not changed since the last one sent is not sent again. The plugin
only reads the game's item containers and bank tab settings, never the bank
layout of other plugins such as Bank Tags. If the bank looks different from
what the plugin expects, nothing is sent and the side panel says so.

**Quests and diaries** is sent after login, once the game has loaded your
quest data, and again when something changes (a started quest can take up to
five minutes), but only if it differs from the last time for that account.

**Pets** reacts to the game's three pet messages ("You have a funny feeling
like you're being followed", "You feel something weird sneaking into your
backpack" and "You have a funny feeling like you would have been followed").
Only which of the three it was is sent, never the chat text. The plugin adds
the pet when the game says which it is (the collection log's "New item added
to your collection log" line, a pet appearing in your inventory, or your new
follower's name), and a guess at where it came from: the kill count, loot or
skill XP closest in time to the message. Either is left out when the plugin
does not know, and a duplicate pet is sent without a pet. Pets are
recognised most reliably when the game's chat notification for new
collection log items is on (in the game's settings, under **Chat**:
"Collection log - New addition notification"). The source guess may use the
name of your latest loot or kill even when **Loot** or **Kill counts** is
off, but only inside the pet event.

**Upload item icons** uploads the icons of the items in your loot and bank.
The plugin asks the server which icons it lacks and uploads only those, right
after a sync and at a lower priority than your data. After you log in, it
also checks the icons of every collection log item, every skill and every
boss and raid on the hiscores. The first time, that uploads what the server
lacks (about 1,800 small images); later logins only ask and upload nothing.
Icons are only stored on your server.

## Queue and offline play
Events are written to a queue on disk before they are sent, and only removed
once the server has confirmed them. So nothing is lost while the server is
down or your internet is out: the plugin retries with increasing waits (up to
5 minutes) and sends everything once the server answers.

The queue lives in RuneLite's own folder
(`.runelite/plugin-data/fireside/queue/`). The side panel shows the full path
and how many events are waiting.

- Every running RuneLite client has its own queue, so you can play two
  accounts at the same time. If a client closes with events still queued, or
  crashes, the next client that syncs sends them, once.
- `rejected.jsonl` keeps events the server rejected, with the server's error
  message. They are not sent again and never deleted automatically. The panel
  shows how many there are.

Sending stops if the server rejects the API key or answers 404 (usually a
wrong server URL). The panel says why. Fix the setting, or press **Test
connection** once it works, and sending resumes. If the server is older than
the plugin needs, events stay queued until the server is updated.

## Disclaimer
Created using intellectual property belonging to Jagex Limited under the terms
of Jagex's Fan Content Policy. This content is not endorsed by or affiliated
with Jagex.

## License
[BSD 2-Clause](LICENSE). The server and dashboard,
[enemyrpg/fireside](https://github.com/enemyrpg/fireside), are MIT licensed.

To build the plugin or contribute, see [CONTRIBUTING.md](CONTRIBUTING.md).

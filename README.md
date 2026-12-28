# Harvey i-Lid Water Softener for Hubitat

A Hubitat Elevation driver for the HarveyArc water softener. It reads the i-Lid through the myHarvey cloud and shows how much salt is left, how many days it should last, and whether the lid is on, needs new batteries or has stopped reporting.

The myHarvey app sends its own alerts to your phone. With the readings in Hubitat you can also use them in your own rules, dashboards and announcements.

This is not an official Harvey product. It uses the same connection as the myHarvey app, which Harvey could change at any time.

## What You Need

- A softener with an i-Lid, already set up in the myHarvey app
- The email address and password you use for that app
- A Hubitat Elevation hub (I have only tested it on a C-8 Pro running 2.5.3)

I have tested it with my own HarveyArc. The library it is based on also supports TwinTec Cobalt softeners (through myHarvey) and AquaCell softeners (through the AquaCell app), so those should work too, but I haven't been able to try them.

## Installing

Install the driver either way, then add the device.

### With Hubitat Package Manager

1. Open Hubitat Package Manager and choose Install, then From a URL.
2. Paste in this address:

   ```
   https://raw.githubusercontent.com/mayhew132/hubitat-harvey-water-softener/main/packageManifest.json
   ```

### By Hand

1. In Hubitat, go to Drivers Code and add a new driver.
2. Choose Import, paste in this address, then save:

   ```
   https://raw.githubusercontent.com/mayhew132/hubitat-harvey-water-softener/main/harvey-ilid-water-softener.groovy
   ```

### Adding the Device

1. Go to Devices, then Add Device, then Virtual, and choose Harvey i-Lid Water Softener. On recent firmware, press All to see it in the list.
2. Open the new device's Preferences, enter the email address and password you use for the app, and save.

The first readings appear within a few seconds. Update Status says OK, or tells you what went wrong.

## Readings

| Attribute | What it shows |
| --- | --- |
| `saltLevel` | The lower of the 2 sides, as a percentage |
| `saltLeftSide`, `saltRightSide` | Each side, as a percentage |
| `saltLeftSideDays`, `saltRightSideDays` | Days until each side runs out |
| `saltDaysRemaining` | Harvey's figure for the whole softener (on mine it follows the side that will last longer) |
| `battery` | The lid's batteries, as a percentage |
| `lidInPlace` | yes or no |
| `wifiStrength` | high, medium or low |
| `healthStatus` | online, or offline if the lid hasn't reported for 3 days |
| `lastReport` | When the lid last sent its readings |
| `lastUpdated` | When Hubitat last checked successfully |
| `updateStatus` | OK, or what went wrong |

While the lid is off, the salt readings stay as they were, because it's the lid that measures the salt.

## Using It in Rules

- Use `saltLevel` for a low salt alert. Harvey's own data marks 10% as red.
- Give `healthStatus` an alert of its own. If the lid's batteries run out, the last salt reading stays where it was and looks fine.
- The softener is checked every 6 hours, which is plenty for the salt. The lid also sends a new reading when it's lifted or put back, so if you want to know sooner that it's been left off, choose every 30 minutes or every hour in Preferences. (Every 3, 12 or 24 hours are there too.)
- The checks run day and night. If a rule plays a sound, limit it to the hours you want.

## Your Password

Hubitat needs your password to sign in, so it is stored in the device's preferences on your hub and in the hub's backups. If you use the same password anywhere else, change it first.

The password itself is never sent. The driver proves that it knows it, in the same way that the library it is based on does (Amazon Cognito's SRP sign-in).

Debug logging leaves out the softener's name, address and serial numbers, so you can share a log if you need help.

## If It Doesn't Work

| Update Status | What to do |
| --- | --- |
| Refused the sign-in | Check the email address and password in Preferences. They are the ones for the app, not for Hubitat |
| Asked for a sign-in step this driver can't do | Open the app and finish whatever it asks for |
| No softener found | Check that the right app is chosen in Preferences, and that the softener shows in that app |
| Anything else | It tries again after 10, 30 and 60 minutes, then at the next check. To see each step, turn on debug logging and press Refresh |

After any of the first 3, the scheduled checks wait about 6 hours before trying again. Saving Preferences or pressing Refresh tries again straight away.

If your account has more than 1 softener, the driver shows the first.

## Credits and Licence

This is a Groovy port of [aioaquacell](https://github.com/Jordi1990/aioaquacell) 1.0.0 by Jordi Epema, the library behind Home Assistant's [AquaCell integration](https://www.home-assistant.io/integrations/aquacell/). Fred Taylor-Young added its support for Harvey softeners. They worked out how the app talks to Harvey's servers, and this driver does the same from Hubitat.

Licensed under the [Apache License 2.0](LICENSE), the same as aioaquacell.

# LightningMace (Paper 1.21.x)
Build: `mvn clean package` -> target/LightningMace.jar -> place in plugins/
Requires Java 21 + Paper 1.21.4+ (you can change the paper-api version in pom.xml)
Command: /lightningmace give [player] | reset [player]   (perm: lightningmace.admin)

Only 1 can be crafted per server (stored in plugins/LightningMace/data.yml) | /lmace resetcraft to allow crafting again | /lmace status

After crafting: the Mace floats above the crafting table for 5 minutes (ceremony.seconds) with an announcement + bossbar, then drops with a yellow glow.

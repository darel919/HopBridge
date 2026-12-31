# Release R8 rules for net2share.
# Compose, WorkManager, and AndroidX ship their own consumer rules, and R8
# keeps manifest-declared components automatically. Add only targeted keeps
# here if a release build or smoke test surfaces a reflection requirement.

# OMRON HEM-7140T1 integration notes

- Target model: OMRON HEM-7140T1.
- Advertising/GATT service: vendor service UUID `0000FE4A-0000-1000-8000-00805F9B34FB`.
- v1.72 adds FE4A-based discovery and registers the connected device as OMRON HEM-7140T1.
- The device does not expose the standard Bluetooth Blood Pressure Service `0x1810`; it uses a proprietary FE4A profile.
- Public information identifies FE4A and some characteristics but does not provide a verified HEM-7140T1 history-read command/response format. This build does not fabricate SYS/DIA/pulse readings or claim history import works.
- Next protocol step: obtain a real GATT transaction trace from a successful OMRON Connect sync, then implement and test the exact request/record parser before enabling import.
- v1.72 test package remains isolated as `com.ryoo.easyhealth.test143`; production applicationId and signing identity are unchanged.

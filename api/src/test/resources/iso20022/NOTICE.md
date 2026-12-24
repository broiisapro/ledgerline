# ISO 20022 schemas

The tests check Ledgerline's bank messages against these two official schemas. They belong to the
organisations that submitted them and are **not covered by this repository's MIT licence**.

| File | Message | Submitted by | Downloaded from, on 24 December 2026 |
|---|---|---|---|
| `pain.001.001.13.xsd` | CustomerCreditTransferInitiationV13 | ISTH and SWIFT | https://www.iso20022.org/message/23503/download |
| `pacs.008.001.14.xsd` | FIToFICustomerCreditTransferV14 | SWIFT | https://www.iso20022.org/message/23500/download |

This is not the official source. The only up-to-date one is https://www.iso20022.org/.

They are used here free of charge under:

- the ISO 20022 [terms of use](https://www.iso20022.org/terms-use) and
  [intellectual property policy](https://www.iso20022.org/intellectual-property-rights)
- SWIFT's [licence for its standards](https://www.iso20022.org/sites/default/files/documents/D7/SWIFTStandards_LIC_OUT_V5_.pdf)

Don't edit the files. `./scripts/fetch-iso20022-xsd.sh` checks that they are still exactly the
published ones.

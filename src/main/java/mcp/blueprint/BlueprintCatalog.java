package mcp.blueprint;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** [Catalog] 内置经 Mindustry v160.9 无头仿真与全四向校验的赛普罗精选蓝图目录。 */
public final class BlueprintCatalog {
    private BlueprintCatalog() {}

    public record Port(String role, String resource, String kind, int x, int y, int dir) {}

    public record Entry(
        String id,
        String name,
        String category,
        String product,
        boolean requiresTitanium,
        boolean requiresWater,
        int powerNetPerSec,
        String estimatedOutput,
        String notes,
        String base64,
        List<Port> ports
    ) {}

    private static final List<Entry> ENTRIES = List.of(
        new Entry(
            "silicon_2",
            "2x Silicon Smelter (Compact No-Ti)",
            "production",
            "silicon",
            false,
            false,
            -60,
            "3.0 silicon/s (100% sim)",
            "No titanium, 0 bridges. Feed sand from south and coal from north; collect silicon from left/right smelter sides.",
            "bXNjaAF4nC2LSwoCMRBEK1/UjQuvoSCim9zBE4hIjL2IZDoyiath7m4ySFFdj2oKBlphEzJX4nr1H+ymo5uK55c770P2yV3mGTb5J6UCebtDsx8I6xJTbLPHSWH750MZKFUasXp/OdSYGbbksTeAbYboR/UQkJ1lkzCAWUg20stLAT9eTB/D",
            List.of(
                new Port("input", "sand", "item", 2, -1, 1),
                new Port("input", "coal", "item", 2, 4, 3),
                new Port("output", "silicon", "item", -1, 1, 2),
                new Port("output", "silicon", "item", 5, 1, 0)
            )
        ),
        new Entry(
            "silicon_4",
            "4x Silicon Smelter (Compact No-Ti)",
            "production",
            "silicon",
            false,
            false,
            -120,
            "5.5 silicon/s (92% sim)",
            "No titanium. Sand enters south bridge, coal enters north bridge; collect silicon along west/east smelter flanks.",
            "bXNjaAF4nC2M0QrCMAxFr2u76V724G848GG+7B/8AhHptiCDrpW2CDL26862M5DkJDc3ENgzlL3RnrS/yheO87mdndRD25x6I1V7WRbkSnakHLLbHVzLiXBwoxqD7dEwVH+u3UTKk0XV2XF4Uh12b/oYi9wZGwWgDIkMKTiwi1xsY8A4ZkiFiXgQiQcSSRKboUiGdV2/obHtG4vffg1FJqY=",
            List.of(
                new Port("input", "sand", "item", 2, -1, 1),
                new Port("input", "coal", "item", 2, 8, 3),
                new Port("output", "silicon", "item", -1, 2, 2),
                new Port("output", "silicon", "item", -1, 4, 2),
                new Port("output", "silicon", "item", 5, 2, 0),
                new Port("output", "silicon", "item", 5, 4, 0)
            )
        ),
        new Entry(
            "silicon_6",
            "6x Silicon Smelter (7x7 No-Ti)",
            "production",
            "silicon",
            false,
            false,
            -180,
            "9.0 silicon/s (100% sim)",
            "No titanium, includes 2 power-nodes. Feed 12 sand/s (2 titanium belts at x=1,5 or 4 copper belts at x=1,2,4,5) and 6 coal/s at x=3 from south; single silicon exit north.",
            "bXNjaAF4nE2N0U7DMAxFb9okHROCR76iEg+Ih/0DX4AQylYzFWXJlGSb0LR/x05bRKI4PtfXNjp0Lda7GAqF8uaOuL8+b67ZhWHzcrvBercln9G8f0AHdyDc5dGP7P98tVgf44VSH+JAeJz1Ph/IF0p4OIWB0pePl37vChu2aRz21LPnTD8xYfV9CrsyxgCbY5IW4IkfGkDx10omCQe5NRjR2dBhOm3Fam2gJ/4rNhXVgnp2zwnPaqHNgmaxqYpWZun/ixSjmtS6T0tZRCNkplaZycfKml/IqS4z",
            List.of(
                new Port("input", "sand", "item", 1, -1, 1),
                new Port("input", "sand", "item", 5, -1, 1),
                new Port("input", "coal", "item", 3, -1, 1),
                new Port("output", "silicon", "item", 3, 7, 1)
            )
        ),
        new Entry(
            "silicon_8",
            "8x Silicon Smelter (High-Throughput Ti)",
            "production",
            "silicon",
            true,
            false,
            -240,
            "11.0 silicon/s (92% sim)",
            "Requires titanium (4 belts). Includes power-node and 5 batteries. Feed 1 coal belt from west and 2 sand belts from north; 1 full titanium belt silicon exits east.",
            "bXNjaAF4nFVR7U7DMAy8Nv1aBqt4Cn5V4ifsHXgChFC3hSmoTaY2Y5qmvTliOHZBI1Zj53wXnxrUKBX02rtgXHhud6hPD8vTaDtL2PLpfEbRtSvTjUhfXpG5tjeYTe23xwp3wYbW2X3fEPBpjn5AvRrsZmuugInfjL3pghlQrtpA+Yhi9EMEqo+9WwfrHRZ7tzHDe+cPzbYNBnrnD2ZonN8YAPf0IQUSirSUmnfOSoq4qchRQs2AkrtxZRRJDsyQUzX1laQs0nC5XL74mP8ev1lXQKUkolVQ4jm5KAvxIgOSOIyVbExRnQjKpITxkkKBm1lkVaKshJNN2kqun8Vh9EhiX//Z12Jfy006yuLpn20ttueinSNlbQT46ptrUwlu5T8uYvoBrq1HBw==",
            List.of(
                new Port("input", "coal", "item", -1, 2, 0),
                new Port("input", "sand", "item", 4, 7, 3),
                new Port("input", "sand", "item", 10, 7, 3),
                new Port("output", "silicon", "item", 15, 2, 0)
            )
        ),
        new Entry(
            "graphite_4",
            "4x Graphite Press (Zero-Power No-Ti)",
            "production",
            "graphite",
            false,
            false,
            0,
            "2.7 graphite/s (100% sim)",
            "No titanium, no power required. Feed coal from north bridge; graphite exits south.",
            "bXNjaAF4nEWMQQ6CMBBFPy1FZaFLLyGJibrhDp7AGFNwAiRIm7YxMYSri60EncXMmz//DwQSjrRUnaPOnaXGtt/nfWWkrhtH+WFXKtnmp2FA0sqCWgt2uSLu5IOQzrbbMcZ6XjJtyFos/c8nvZRBYpVxZLApTHOvKPsdgBX+xYAoNHDmRyQ8IBDzJL7MJ0ksgn0cx3cwT+Gg4wPExyux",
            List.of(
                new Port("input", "coal", "item", 2, 6, 3),
                new Port("output", "graphite", "item", 2, -1, 3)
            )
        ),
        new Entry(
            "metaglass_4",
            "4x Kiln Metaglass (Compact No-Ti)",
            "production",
            "metaglass",
            false,
            false,
            -144,
            "4.0 metaglass/s (100% sim)",
            "No titanium. Sand enters south bridge, lead enters north bridge; collect metaglass along west/east kiln flanks.",
            "bXNjaAF4nCVMQQrCMBAcm6SVevDgNxQUeuoffIGIpHYpxTSRJAhS+nVrtl3YnRl2ZqCwFSifzkay8arfOIznejSk2/pyDNq2dTVNyI1uyARktzuk1QNhN1DUndEhPCoB+eqNxb7xfdvRKbV96Os88uB8JA+gTIsMy0hgw7xYZaIsMyxHKDYwk4p9/FJroFgC8zz/Eoi1TXDbH3Z9IvA=",
            List.of(
                new Port("input", "sand", "item", 2, -1, 1),
                new Port("input", "lead", "item", 2, 8, 3),
                new Port("output", "metaglass", "item", -1, 2, 2),
                new Port("output", "metaglass", "item", -1, 4, 2),
                new Port("output", "metaglass", "item", 5, 2, 0),
                new Port("output", "metaglass", "item", 5, 4, 0)
            )
        ),
        new Entry(
            "metaglass_6",
            "6x Kiln Metaglass (Inline Ti)",
            "production",
            "metaglass",
            true,
            false,
            -216,
            "5.2 metaglass/s (87% sim)",
            "Requires titanium (3 belts). Feed sand and lead from west; metaglass exits east.",
            "bXNjaAF4nE2PQQrCMBBFf5ukrVUQ915BEBcuvIMnEJGoQaJtKm0qiPTuZjpaTQgz/8/MS4IJlEB+qpw3zm/1HbPXcvMqjdeXQjfNZtV1SAp9NEWDeLeHdLo0GA8Nh7XCzFuvnW3LReA8zLOqMT3W9nwxP0PebOGQNFXtTY3s2rqTt5UDMA8HEfolKAs75RwsxU/GYfduSMiVgyuoRSBWJCMq/EMk3SBCiFkJDvKfrPgF6sMgo29L+KovivIwmjIxJSIpwTVJoxmTsoGUcXnEpOhDyvkzYwpv8gcqeg==",
            List.of(
                new Port("input", "sand", "item", -1, 1, 0),
                new Port("input", "lead", "item", -1, 3, 0),
                new Port("output", "metaglass", "item", 12, 2, 0)
            )
        ),
        new Entry(
            "steam_coal_2",
            "2x Steam Generator (660/s Shallow Water)",
            "power",
            "power",
            false,
            true,
            660,
            "+660 power/s (100% sim)",
            "No titanium. Place pump row on shallow water (generators can sit on land). Includes power-node and battery; feed ~1.4 coal/s from north.",
            "bXNjaAF4nDXJawrCMBAE4GkSKwShJ+kf7+EJRMo2LirkRZoiIt7dpKHLst8wCwUloU3wmX2+UIT4/tBbmtkuENcblCfHOC2ZyU0mkJ3OBwyOzZP8y5Ad4+oihu0/PthzohwSdAxvTqMPd0afwpo54ThTLn4AaOzTNURD7lVXV1REq2XJG6Kiyin8AVWIJMI=",
            List.of(
                new Port("input", "coal", "item", 1, 4, 3)
            )
        ),
        new Entry(
            "steam_coal_4",
            "4x Steam Generator (1320/s Shallow Water)",
            "power",
            "power",
            false,
            true,
            1320,
            "+1320 power/s (100% sim)",
            "No titanium. Place bottom pump row on shallow water (generators can sit on land). Includes 2 power-nodes; feed ~2.7 coal/s from north.",
            "bXNjaAF4nDWNWwrCMBBFp0kaSxH74zb65zZcgUgZ07EKedGmFhH3burQIXByMpcbqEBJqE3wiXw6YwTx+YK2eCM7gbhcQXl0BPspEbrOBLTdqYTGkXmgfxq0bZxdhOa/bwfyNGIKI9QxLDS2PvQEh9n3NN5tWNoBE0GVv3vRO6cAjrBNwRAMyVCMkqEZuy1erEcwFEOvEFwg812uHYJNsim2kk2vzyJ3ZvsB0OEorg==",
            List.of(
                new Port("input", "coal", "item", 1, 4, 3)
            )
        ),
        new Entry(
            "steam_water_1",
            "Self-Powered Water Steam (+261/s No-Coal)",
            "power",
            "power",
            false,
            true,
            261,
            "+261 net power/s (self-sustained sim)",
            "No titanium, zero coal needed. All pumps must sit on shallow water. Includes power-node and battery; briefly link any power source (e.g. solar/combustion) to kickstart the cultivator.",
            "bXNjaAF4nDWMWwrCMBREp0lUKEhX0g8X4gqklNt60UJepLcWEfduauj8nOEwDAyMRj0GL+zlShHq88XR0sB2hrp1MJ4c4zwLk+tXEk795YDG8fgkP41k27i4iOY/aB/sOZGElD8XK9Or9BhWTq0Pd8ZpIMknbwA19lQFqkDvqtqU2qCLNrnrstRlmfEDyJwm8g==",
            List.of()
        ),
        new Entry(
            "cryofluid_3",
            "3x Cryofluid Mixer (36/s)",
            "production",
            "cryofluid",
            true,
            false,
            -180,
            "36.0 cryofluid/s (100% sim)",
            "Requires titanium. Feed titanium and water from west; cryofluid exits west at y+4. Connect external power.",
            "bXNjaAF4nD2NQQ7CIBREp/DpQmM8gGfoynN4AmNMbTHBUKotJBrj3aVOK4FM+PMeoESpsWr6EG2Ih/oO9f6g9PXF+hHqeIKEurNYN8Orv/rk2vPeoBz6FO2A7X9ade6ZB5t78qOt8nNtchEb7x5TueDz9ZZCE10fAOzAVfCoHBqFziG/DbO0uStypyWH/Ch2ioCirqgr6oqIJqepa+qanVAX6kJdqAuR+RtD3VA30/gLqawpKA==",
            List.of(
                new Port("input", "titanium", "item", -1, 0, 0),
                new Port("input", "water", "liquid", -1, 5, 0),
                new Port("output", "cryofluid", "liquid", -1, 4, 2)
            )
        ),
        new Entry(
            "plastanium_3",
            "3x Plastanium Compressor (3.0/s)",
            "production",
            "plastanium",
            true,
            false,
            -540,
            "3.0 plastanium/s (100% sim)",
            "Requires titanium. Includes power-node. Feed oil from west bottom and titanium from west top; plastanium exits east.",
            "bXNjaAF4nEWMTU4DMQyFX5PMUFUUiQUb7jArztETIIRCx6CgjBPyQ4UQdyeJJbAXz997tjFj1jicAxficrIR6vsHs7cv5DPU4xMM241wHb3NxbKr2/PDFY7efVS3LinUQgnHWH2mpX1Zqys4xHChtHBYCXf/hy3fYqKcQ8JtcX8mf9JXs/bvlc/FBcZN5ZXSqw+X5c0WAnAPqV3rUUpICxmxpi56BE2UiOliRqDNONmZlg3SQkZoEurbY7ONU9s0wxAyQn3AjO6M/1MnJaRFxrtfbbY3ww==",
            List.of(
                new Port("input", "oil", "liquid", -1, 0, 0),
                new Port("input", "titanium", "item", -1, 5, 0),
                new Port("output", "plastanium", "item", 6, 4, 0)
            )
        ),
        new Entry(
            "pyratite_3",
            "3x Pyratite Mixer (2.25/s)",
            "production",
            "pyratite",
            true,
            false,
            -36,
            "2.25 pyratite/s (100% sim)",
            "Requires titanium belts. Feed coal, lead, and sand (interchangeable across the 3 input channels) from west; pyratite exits west or east at y+0.",
            "bXNjaAF4nDXMQQrCMBAF0N/MJC1dCJ7ClSvP4QlEJEoWFZtKTcUi3t2OHwNDEub/h4BG0F6GXFIu+3iHe38QbvGcbg+4wxGaY5/Q3ucxlq6k004RxmEqaURznfKldEPGelnF3E39dpGeaR5GrP6Nbd+9ljCwAU/FcbARWS7hz0NsFxirLVX9K79CZWOXt0plSdvUAAEG7O1IO9KOtCPtSAtpYUFIC2khLaSVtDKppJW0klbSStqT9ix40p60J+0t+QW1dCJ7",
            List.of(
                new Port("input", "coal", "item", -1, 1, 0),
                new Port("input", "lead", "item", -1, 6, 0),
                new Port("input", "sand", "item", -1, 7, 0),
                new Port("output", "pyratite", "item", -1, 0, 2),
                new Port("output", "pyratite", "item", 6, 0, 0)
            )
        ),
        new Entry(
            "blast_3",
            "3x Blast Mixer (2.25/s)",
            "production",
            "blast-compound",
            true,
            false,
            -72,
            "2.25 blast-compound/s (100% sim)",
            "Requires titanium belts. Feed spore-pod and pyratite from west bottom; blast-compound exits east top.",
            "bXNjaAF4nDWMTQrCMBSEJ7+Krlx7hq48hycQkbRkEWkTaV9FEe9u08HA8JJ53xd4eINdV7LELOfwgP584fvQxn6CvlxhcxgiNm0fJrmdLLb3OXeSSoYfyyxxxEGShJzmoVm+ecZ3GbFf8WZIr2UPHMGjGI0aZZZh+HK1V39oRVRNHQ4gxKreNXVNXVM31A0RQ91Qt9Qtd5a6pW6pO+qOiKPuav0DgJwfJQ==",
            List.of(
                new Port("input", "spore-pod", "item", -1, 0, 0),
                new Port("input", "pyratite", "item", -1, 1, 0),
                new Port("output", "blast-compound", "item", 6, 5, 0)
            )
        ),
        new Entry(
            "coal_centrifuge_6",
            "6x Coal Centrifuge (12/s from Oil)",
            "production",
            "coal",
            true,
            false,
            -252,
            "12.0 coal/s (100% sim)",
            "Requires titanium. Feed oil from east center; coal exits west on both top and bottom belts.",
            "bXNjaAF4nEXL0QrCIBgF4NOvWxCM2F0vsdveoieIGLZZCLatTYOI3j3duUjQX4/nQ4mtwq4bh2CHcDIT5PNF6c3V+gVyvkAP5mFRd6PxbZc6s7vFu22PGnVwwQwuPprEX/Y9ztjnWvOvofLuGV3fzGMMdkY1Rb/Y3O+jCwAOWJds0pG2pKHWGzR/ypzlt6g0FF9rKHRCJ3RCJ6woOkWnGGo6TafpNJ1mpaAr6Ioc/gDIlimE",
            List.of(
                new Port("input", "oil", "liquid", 6, 3, 2),
                new Port("output", "coal", "item", -1, 0, 2),
                new Port("output", "coal", "item", -1, 6, 2)
            )
        ),
        new Entry(
            "scrap_sand_8",
            "8x Pulverizer Scrap-to-Sand (11.5/s No-Ti)",
            "production",
            "sand",
            false,
            false,
            -240,
            "11.5 sand/s (96% sim)",
            "No titanium. Includes power-node. Feed scrap from north (x=1,2,3); sand exits south.",
            "bXNjaAF4nFWOW27CMBBFb2I7INSWz64iEp+IPbACVCETT1FQsCPHAQFi6W06sUsrRrLnec8MFAqBWeVsIBvWusXrbbG6dZXX7Wp5v6No9I6aDvnmA9LqI+ElNredtma7LDDf+drsqWTEiS7OY9b2zYl8fSWPt94a8p+NO5d7HYh77ky+tM4Q5jULfCBTdo6dx/TQ2yrUzgJ454dsgmQ5svhHE5O/eKzK0WUx5C9PmUgamYoqcoZh+HooBbs8kcV/U3IqFTCF4kghgrLHfMwiWCSweAbL53tlWiB5AQ98/94rR+kPCRNBdw==",
            List.of(
                new Port("input", "scrap", "item", 1, 6, 3),
                new Port("input", "scrap", "item", 2, 6, 3),
                new Port("input", "scrap", "item", 3, 6, 3),
                new Port("output", "sand", "item", 2, -1, 3)
            )
        ),
        new Entry(
            "unit_mono_1",
            "1x Mono Air Factory (Auto-Miner No-Ti)",
            "unit",
            "mono",
            false,
            false,
            -72,
            "1 mono / 35s (sim verified)",
            "No titanium. Pre-configured air-factory for mono + power-node. Feed silicon (x+0) and lead (x+2) from south; use command_units set_command mine for auto-mining.",
            "bXNjaAF4nBWLWwrCMBQFJw9E2rX0w4W4ApES6xUK7b0lRqWIezf5mRk4HCIx0E2mRbSc04b//jgs6SbLE3+5EjWtQv/SuYyrqY2nQJ/mPDzSVCzvHOv5Lbtlus0+kge1uwARHN7Vcq6xGd/kCXXiD91uGoA=",
            List.of(
                new Port("input", "silicon", "item", 0, -1, 1),
                new Port("input", "lead", "item", 2, -1, 1)
            )
        ),
        new Entry(
            "unit_flare_1",
            "1x Flare Air Factory (Raider/Scout No-Ti)",
            "unit",
            "flare",
            false,
            false,
            -72,
            "1 flare / 15s (sim verified)",
            "No titanium. Pre-configured air-factory for flare + power-node. Feed silicon (x+1) from south.",
            "bXNjaAF4nBWLUQrCQAwFX3YXkdar9MODeAKREmsKhW1S4lYpxbu7/ZphYJCQIprBtIiWGy8I+w+nzE/Jb4T7A0l5FlxWnUo/ZnbprxEtT96NPBTzDed6f2QzR7PYV7xTewmACBACVQMRDlKoscofR2IazQ==",
            List.of(
                new Port("input", "silicon", "item", 1, -1, 1)
            )
        ),
        new Entry(
            "unit_poly_1",
            "1x Poly Auto-Repair/Rebuild Line (No-Ti)",
            "unit",
            "poly",
            false,
            false,
            -252,
            "1 poly / 35s (sim verified)",
            "Zero titanium! air-factory (mono) directly feeds additive-reconstructor to produce poly drones. Feed silicon+lead from south and silicon+graphite from east; then set_command repair or rebuild.",
            "bXNjaAF4nBXMQQrCMBAF0D9JbKXde4suPIgnECmxGSEQk5KmlSDe3cls/vszMDDoNYYlxcKx3OwK9f2hC/bJYYO6P2CifTPGPfoyrynU+WowWp+nl11KyhUX65wv/uAps/zZSt7bAWcpB1fRsKYP5ykmxwB6gKBIRETCE0ihjUQDaWhZizUMVIsO6g8VpiPf",
            List.of(
                new Port("input", "silicon", "item", 0, -1, 1),
                new Port("input", "lead", "item", 2, -1, 1),
                new Port("input", "silicon", "item", 4, 4, 2),
                new Port("input", "graphite", "item", 4, 6, 2)
            )
        ),
        new Entry(
            "defense_hail_4",
            "4x Hail Blackout-Proof Bunker (No-Ti)",
            "defense",
            "defense",
            false,
            false,
            -36,
            "4 graphite hail + 3 large walls + 2 menders (4/4 loaded sim)",
            "No titanium, fires during blackouts! Front walls face north (rotate to match enemy direction). Feed graphite (or silicon/pyratite) from west at y+0; battery buffers menders.",
            "bXNjaAF4nCWMXQrCMBCEp/lT+lDwwWP0zWt4AhGJdqtCTEoaLUW8u9kkS/Zjd2YHBlqivQWfyKejnSC+Pxhnr+RmiNMZytsXoRtoJD/T5WGf7nLYYHcL00SxX6xzvbPxTlCswbzIDxSxzZkfWkNEO4UlO30YCJurTYniiu7NrtGFpb/bRAD2+UNyExWK0ZQ5o2GIUsVQlqpCM/gm22TxNqzkWw2ec1NV0wyD8kwJr1EMWZeqTprj/tnIKzA=",
            List.of(
                new Port("input", "graphite", "item", -1, 0, 0)
            )
        ),
        new Entry(
            "defense_duo_4",
            "4x Duo Blackout-Proof Bunker (No-Ti)",
            "defense",
            "defense",
            false,
            false,
            -36,
            "4 copper/graphite duo + 3 large walls + 2 menders (4/4 loaded sim)",
            "No titanium, zero-power firing backup bunker. Front walls face north (rotate to match enemy direction). Feed copper or graphite from west at y+0.",
            "bXNjaAF4nCWMXQ6CMBCEB/qjIdHEB4/Bm9fwBMaQAgsvtSW1SIjx7nbbbrpfdmd2oKEEmsG7SC7ezYL6+4O2pif7Rv14QjrzIpxGmsi9qRtX390OuAx+WSi0m7G2tSbMBJEk6Be5kQKOKfFDuw9oFr8lo/Mj4dCbGCnsOK/smqzf2tlEAnBNH4JbXSAZVZ4TKkadKxvyUhYoBt8km8jeipV0q8BzarJoiqGRn87hJYohylKWSXHcHx4OKoI=",
            List.of(
                new Port("input", "copper", "item", -1, 0, 0)
            )
        )
    );

    public static List<Entry> all() {
        return ENTRIES;
    }

    public static Entry find(String id) {
        if (id == null) return null;
        String needle = id.trim();
        if (needle.isEmpty()) return null;
        for (Entry entry : ENTRIES) {
            if (entry.id.equalsIgnoreCase(needle)) return entry;
        }
        return null;
    }

    public static List<Entry> filter(String category, String product, Boolean noTitanium) {
        String cat = category == null ? null : category.trim().toLowerCase(Locale.ROOT);
        String prod = product == null ? null : product.trim().toLowerCase(Locale.ROOT);
        List<Entry> out = new ArrayList<>();
        for (Entry entry : ENTRIES) {
            if (cat != null && !cat.isEmpty() && !entry.category.equalsIgnoreCase(cat)) continue;
            if (prod != null && !prod.isEmpty() && !entry.product.equalsIgnoreCase(prod)) continue;
            if (noTitanium != null && noTitanium && entry.requiresTitanium) continue;
            out.add(entry);
        }
        return out;
    }
}

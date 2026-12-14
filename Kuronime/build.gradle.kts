version = 2

cloudstream {
    description = "Nonton Streaming Anime Subtitle Indonesia dari Kuronime"
    authors = listOf("StreamID")

    /**
     * Status int:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA",
    )

    requiresResources = false
    language = "id"

    iconUrl = "https://images.kuroni.me/r/1/68/f1/68f17b1a3e1cf725b7faea192c2f859e4700c7ce10d0fd967b0b4a62b324d2c6.png"
}

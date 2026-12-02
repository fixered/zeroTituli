// use an integer for version numbers
version = 1

cloudstream {
    language = "it"
    description = "Film e serie da VixSrc (vixsrc.to), con schede e ricerca da TMDb."
    authors = listOf("fixered")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1
    tvTypes = listOf(
        "TvSeries",
        "Movie",
    )

    iconUrl = "https://vixsrc.to/favicon.ico"
}

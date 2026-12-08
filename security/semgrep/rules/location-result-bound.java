interface SpringDataLocationRepository {
    // ruleid: busbooking-location-search-without-native-result-cap
    @Query(value = """
        SELECT * FROM locations WHERE LOWER(name) = LOWER(:query)
        ORDER BY id
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query);

    // ok: busbooking-location-search-without-native-result-cap
    @Query(value = """
        SELECT * FROM locations WHERE LOWER(name) = LOWER(:query)
        ORDER BY id
        LIMIT 100
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query, Integer unused);

    // ruleid: busbooking-location-search-without-native-result-cap
    @Query(value = """
        SELECT * FROM locations WHERE LOWER(name) = LOWER(:query)
        ORDER BY id LIMIT ALL
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query, Long unused);

    // ruleid: busbooking-location-search-without-native-result-cap
    @Query(value = """
        SELECT * FROM locations WHERE LOWER(name) = LOWER(:query)
        ORDER BY id
        LIMIT 101
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query, Boolean unused);
}

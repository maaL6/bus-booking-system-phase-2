interface SpringDataLocationRepository {
    @Query(value = """
        SELECT * FROM locations ORDER BY id
        LIMIT 100
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query);
}

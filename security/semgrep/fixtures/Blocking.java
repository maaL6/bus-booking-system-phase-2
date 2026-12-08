interface SpringDataLocationRepository {
    @Query(value = """
        SELECT * FROM locations ORDER BY id
        """, nativeQuery = true)
    List<LocationEntity> search(@Param("query") String query);
}

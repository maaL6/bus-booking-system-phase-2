class SpringAccessFixture {
    void configure(Access access) {
        // ruleid: busbooking-spring-public-fallback
        access.anyRequest().permitAll();
        // ok: busbooking-spring-public-fallback
        access.anyRequest().denyAll();

        // ruleid: busbooking-spring-public-admin-tree
        access.requestMatchers("/api/admin/**").permitAll();
        // ok: busbooking-spring-public-admin-tree
        access.requestMatchers("/api/admin/**").hasAnyRole("ADMIN", "SUPER_ADMIN");
        // ok: busbooking-spring-public-admin-tree
        access.requestMatchers("/api/locations").permitAll();
    }
}

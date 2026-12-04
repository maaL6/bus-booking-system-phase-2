class Candidate {
    void configure(Access access) {
        access.anyRequest().denyAll();
        access.requestMatchers("/api/admin/**").hasRole("ADMIN");
    }
}

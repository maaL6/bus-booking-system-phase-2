class Blocking {
    void configure(Access access) {
        access.anyRequest().permitAll();
    }
}

package com.example.booking.resource.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResourceRepository extends JpaRepository<Resource, UUID> {

}

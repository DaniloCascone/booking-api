package com.example.booking.security;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class JwtIdentityTestController {

	@GetMapping("/test/identity")
	public String identity(@AuthenticationPrincipal Jwt jwt) {
		return jwt.getSubject();
	}

}

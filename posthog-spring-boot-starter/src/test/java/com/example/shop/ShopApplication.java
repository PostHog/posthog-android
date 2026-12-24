package com.example.shop;

import com.example.payments.Gateway;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Lives outside com.posthog, whose frames the SDK never marks as the application's own. */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import(ShopApplication.Checkout.class)
public class ShopApplication {

    @RestController
    static class Checkout {

        @GetMapping("/checkout")
        String checkout() {
            Gateway.charge();
            return "paid";
        }
    }
}

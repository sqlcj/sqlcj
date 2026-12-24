package com.example.app.ordering.infrastructure;

import com.example.app.ordering.domain.Customer;
import com.example.app.ordering.domain.CustomerStore;
import com.example.app.ordering.infrastructure.db.repositories.CustomerRepository;

import java.util.Optional;

public class JdbcCustomerStore implements CustomerStore {
    private final CustomerRepository customerRepository;

    public JdbcCustomerStore(CustomerRepository customerRepository) {
        this.customerRepository = customerRepository;
    }

    @Override
    public Optional<Customer> findById(long id) {
        return customerRepository.findCustomer(id)
            .map(usersRow -> new Customer(usersRow.id(), usersRow.name()));
    }
}

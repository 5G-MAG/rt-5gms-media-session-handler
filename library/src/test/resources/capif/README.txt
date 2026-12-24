Test fixtures of the CAPIF API invoker tests (generated with openssl for these tests, valid until 2126, never used outside them):
  ca.pem          the root CA that the CAPIF core function test double and the API invoker both trust (the "root CA certificate" of the enrolment information)
  other-ca.pem    a root CA that issued nothing, for the test that a CAPIF core function with an unknown certificate is refused
  ccf.pem, ccf-key.pem          the server certificate (127.0.0.1) and key of the CAPIF core function test double
  invoker.pem, invoker-key.pem  the client certificate that the test double issues to the API invoker at onboarding, and the key pair that the tests make the API invoker use

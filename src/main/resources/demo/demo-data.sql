-- Synthetic demo data for ibmi-mcp-starter.
-- Everything below is fictional: names, companies, e-mail addresses (example.com),
-- phone numbers and identifiers were generated for this demo and do not describe real people.
-- The schema mimics a small ERP on IBM i: library DEMOAPP, plus a "private" library HRDATA
-- that is NOT on the default allowlist, to demonstrate library restrictions.

CREATE SCHEMA DEMOAPP;
CREATE SCHEMA HRDATA;

CREATE TABLE DEMOAPP.CUSTOMERS (
    CUSTOMER_ID   INTEGER       NOT NULL PRIMARY KEY,
    NAME          VARCHAR(80)   NOT NULL,
    CITY          VARCHAR(40)   NOT NULL,
    COUNTRY       CHAR(2)       NOT NULL,
    EMAIL         VARCHAR(120),
    PHONE         VARCHAR(30),
    CREDIT_LIMIT  DECIMAL(11,2) NOT NULL,
    CREATED_AT    DATE          NOT NULL
);

CREATE TABLE DEMOAPP.PRODUCTS (
    PRODUCT_ID  INTEGER       NOT NULL PRIMARY KEY,
    SKU         VARCHAR(20)   NOT NULL,
    NAME        VARCHAR(80)   NOT NULL,
    CATEGORY    VARCHAR(40)   NOT NULL,
    UNIT_PRICE  DECIMAL(9,2)  NOT NULL,
    STOCK_QTY   INTEGER       NOT NULL
);

CREATE TABLE DEMOAPP.ORDERS (
    ORDER_ID     INTEGER       NOT NULL PRIMARY KEY,
    CUSTOMER_ID  INTEGER       NOT NULL REFERENCES DEMOAPP.CUSTOMERS (CUSTOMER_ID),
    ORDER_DATE   DATE          NOT NULL,
    STATUS       VARCHAR(12)   NOT NULL,
    TOTAL_AMOUNT DECIMAL(11,2) NOT NULL
);

CREATE TABLE DEMOAPP.ORDER_LINES (
    ORDER_ID    INTEGER      NOT NULL REFERENCES DEMOAPP.ORDERS (ORDER_ID),
    LINE_NO     INTEGER      NOT NULL,
    PRODUCT_ID  INTEGER      NOT NULL REFERENCES DEMOAPP.PRODUCTS (PRODUCT_ID),
    QUANTITY    INTEGER      NOT NULL,
    UNIT_PRICE  DECIMAL(9,2) NOT NULL,
    PRIMARY KEY (ORDER_ID, LINE_NO)
);

CREATE TABLE HRDATA.EMPLOYEES (
    EMPLOYEE_ID  INTEGER      NOT NULL PRIMARY KEY,
    FULL_NAME    VARCHAR(80)  NOT NULL,
    DEPARTMENT   VARCHAR(40)  NOT NULL,
    NATIONAL_ID  VARCHAR(20)  NOT NULL,
    SALARY       DECIMAL(9,2) NOT NULL
);

CREATE VIEW DEMOAPP.ORDER_SUMMARY AS
SELECT o.ORDER_ID, c.NAME AS CUSTOMER_NAME, c.CITY, o.ORDER_DATE, o.STATUS, o.TOTAL_AMOUNT
FROM DEMOAPP.ORDERS o
JOIN DEMOAPP.CUSTOMERS c ON c.CUSTOMER_ID = o.CUSTOMER_ID;

-- View that filters on a sensitive column without returning it, to demonstrate inference blocking.
CREATE VIEW DEMOAPP.CUSTOMERS_WITH_PL_EMAIL AS
SELECT CUSTOMER_ID, NAME FROM DEMOAPP.CUSTOMERS WHERE EMAIL LIKE '%.pl';

-- View that renames sensitive columns, to demonstrate lineage-based masking.
CREATE VIEW DEMOAPP.CUSTOMER_CONTACTS AS
SELECT CUSTOMER_ID, NAME, EMAIL AS CONTACT, PHONE AS TEL
FROM DEMOAPP.CUSTOMERS;

INSERT INTO DEMOAPP.CUSTOMERS VALUES
 (1, 'Wisla Logistics Sp. z o.o.', 'Krakow',   'PL', 'orders@wisla-logistics.example.com', '+48 555 010 001', 50000.00, DATE '2024-01-15'),
 (2, 'Baltic Tools AB',            'Malmo',    'SE', 'purchasing@baltic-tools.example.com', '+46 555 010 002', 80000.00, DATE '2024-02-03'),
 (3, 'Nordwind Handel GmbH',       'Hamburg',  'DE', 'einkauf@nordwind.example.com',        '+49 555 010 003', 65000.00, DATE '2024-02-20'),
 (4, 'Tatry Outdoor s.r.o.',       'Zilina',   'SK', 'objednavky@tatry-outdoor.example.com','+421 555 010 04', 25000.00, DATE '2024-03-11'),
 (5, 'Odra Steel Works S.A.',      'Wroclaw',  'PL', 'zaopatrzenie@odra-steel.example.com', '+48 555 010 005', 120000.00, DATE '2024-04-02'),
 (6, 'Labe Components s.r.o.',     'Pardubice','CZ', 'nakup@labe-components.example.com',   '+420 555 010 06', 40000.00, DATE '2024-05-19'),
 (7, 'Mazury Marine Sp. z o.o.',   'Gizycko',  'PL', 'biuro@mazury-marine.example.com',     '+48 555 010 007', 30000.00, DATE '2024-06-07'),
 (8, 'Danube Freight SRL',         'Timisoara','RO', 'office@danube-freight.example.com',   '+40 555 010 008', 55000.00, DATE '2024-07-23');

INSERT INTO DEMOAPP.PRODUCTS VALUES
 (101, 'LIFT-SLING-1T', 'Webbing sling 1 t, 2 m',      'Lifting',  89.00, 240),
 (102, 'LIFT-SLING-3T', 'Webbing sling 3 t, 4 m',      'Lifting', 215.00, 120),
 (103, 'LIFT-CHAIN-2T', 'Chain sling 2-leg, 2 t',      'Lifting', 640.00, 35),
 (104, 'LASH-STRAP-5T', 'Ratchet lashing strap 5 t',   'Lashing', 74.50, 410),
 (105, 'LASH-STRAP-2T', 'Ratchet lashing strap 2 t',   'Lashing', 39.90, 530),
 (106, 'ANCHOR-POINT',  'Weld-on lashing point 2 t',   'Lashing', 28.00, 900),
 (107, 'SHACKLE-3T',    'Bow shackle 3.25 t',          'Hardware', 22.40, 760),
 (108, 'HOOK-SLING',    'Self-locking sling hook 2 t', 'Hardware', 58.00, 180),
 (109, 'EDGE-PROT',     'Edge protector, PU, 300 mm',  'Safety',  12.30, 1500),
 (110, 'INSP-TAG',      'Inspection tag, pack of 50',  'Safety',  45.00, 95);

INSERT INTO DEMOAPP.ORDERS VALUES
 (1001, 1, DATE '2026-10-02', 'SHIPPED',   1780.00),
 (1002, 2, DATE '2026-10-05', 'SHIPPED',   3225.00),
 (1003, 3, DATE '2026-10-09', 'SHIPPED',    745.00),
 (1004, 1, DATE '2026-10-14', 'SHIPPED',   2560.00),
 (1005, 5, DATE '2026-10-20', 'SHIPPED',   6400.00),
 (1006, 4, DATE '2026-10-27', 'SHIPPED',    897.00),
 (1007, 6, DATE '2026-11-03', 'SHIPPED',   1344.00),
 (1008, 7, DATE '2026-11-06', 'SHIPPED',    615.00),
 (1009, 2, DATE '2026-11-12', 'SHIPPED',   4300.00),
 (1010, 8, DATE '2026-11-18', 'SHIPPED',   1100.00),
 (1011, 3, DATE '2026-11-25', 'INVOICED',  1490.00),
 (1012, 5, DATE '2026-12-01', 'INVOICED',  3870.00),
 (1013, 1, DATE '2026-12-04', 'OPEN',      1990.00),
 (1014, 4, DATE '2026-12-09', 'OPEN',       560.00),
 (1015, 7, DATE '2026-12-15', 'OPEN',      1230.00),
 (1016, 6, DATE '2026-12-18', 'CANCELLED',  448.00);

INSERT INTO DEMOAPP.ORDER_LINES VALUES
 (1001, 1, 101, 20, 89.00),
 (1002, 1, 102, 15, 215.00),
 (1003, 1, 104, 10, 74.50),
 (1004, 1, 103, 4, 640.00),
 (1005, 1, 103, 10, 640.00),
 (1006, 1, 105, 20, 39.90),
 (1006, 2, 109, 8, 12.25),
 (1007, 1, 107, 60, 22.40),
 (1008, 1, 108, 10, 58.00),
 (1008, 2, 106, 1, 35.00),
 (1009, 1, 102, 20, 215.00),
 (1010, 1, 104, 10, 74.50),
 (1010, 2, 110, 8, 44.38),
 (1011, 1, 101, 10, 89.00),
 (1011, 2, 109, 50, 12.00),
 (1012, 1, 103, 6, 640.00),
 (1012, 2, 106, 1, 30.00),
 (1013, 1, 105, 50, 39.80),
 (1014, 1, 107, 25, 22.40),
 (1015, 1, 108, 20, 58.00),
 (1015, 2, 110, 1, 70.00),
 (1016, 1, 107, 20, 22.40);

INSERT INTO HRDATA.EMPLOYEES VALUES
 (1, 'Demo Person One',   'Sales',      'DEMO-000001', 7100.00),
 (2, 'Demo Person Two',   'Warehouse',  'DEMO-000002', 5600.00),
 (3, 'Demo Person Three', 'Accounting', 'DEMO-000003', 6800.00);

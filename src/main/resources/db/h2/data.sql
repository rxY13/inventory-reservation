INSERT INTO stock (sku, available)
SELECT 'notebook', 5 WHERE NOT EXISTS (SELECT 1 FROM stock WHERE sku = 'notebook');
